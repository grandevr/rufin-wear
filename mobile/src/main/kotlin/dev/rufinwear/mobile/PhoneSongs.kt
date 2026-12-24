package dev.rufinwear.mobile

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.InAppMp4Muxer
import androidx.media3.transformer.Transformer
import dev.rufinwear.protocol.Problem
import dev.rufinwear.relay.MusicTrouble
import dev.rufinwear.relay.PhoneMusic
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** Reads the music on this phone, and makes songs smaller for the watch. */
class PhoneSongs(private val context: Context) : PhoneMusic {
    val allowed get() = ContextCompat.checkSelfPermission(context, PERMISSION) == PackageManager.PERMISSION_GRANTED

    override fun open(path: String, uri: String): InputStream? {
        if (!allowed) throw MusicTrouble(Problem.NoMusicServer)
        return find(path, uri)?.let { context.contentResolver.openInputStream(it) }
    }

    /**
     * Rufin names a file by its whole path, by its path in a folder the user chose, whose own place it doesn't tell,
     * or by the volume and the path there. Its [uri] of the song tells files of the same name apart.
     */
    private fun find(path: String, uri: String): Uri? {
        val parts = (if ("://" in path) Uri.parse(path).path.orEmpty() else path).split('/').filter { it.isNotEmpty() }
        val volumes = if (Build.VERSION.SDK_INT >= 29) MediaStore.getExternalVolumeNames(context) else emptySet()
        val end = "/" + (if (parts.size > 1 && parts.first() in volumes) parts.drop(1) else parts).joinToString("/")
        @Suppress("DEPRECATION") val place = MediaStore.Audio.Media.DATA
        val all = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val columns = arrayOf(MediaStore.Audio.Media._ID, place) + if (Build.VERSION.SDK_INT >= 29) arrayOf(MediaStore.Audio.Media.VOLUME_NAME) else emptyArray()
        val alike = context.contentResolver.query(all, columns, "${MediaStore.Audio.Media.DISPLAY_NAME}=?", arrayOf(end.substringAfterLast('/')), null)?.use { files ->
            buildList { while (files.moveToNext()) add(Found(files.getString(0), files.getString(1).orEmpty(), if (files.columnCount > 2) files.getString(2) else "external")) }
        }.orEmpty().filter { it.path.endsWith(end) }
        val found = alike.firstOrNull { file -> file.names().any { uri == "rufin:document/$it" } }
            ?: alike.firstOrNull { it.path == end }
            // Rather no song than the wrong one.
            ?: alike.singleOrNull()
        return found?.let { Uri.withAppendedPath(all, it.id) }
    }

    /** A file as Android lists it. */
    private class Found(val id: String, val path: String, val volume: String) {
        /** What Rufin can call it: a digest of its number, or of its place when it had none yet. */
        fun names() = listOfNotNull(digest("media", volume, id), document()?.let { digest("document", "com.android.externalstorage.documents", it) })

        private fun document() = when {
            path.startsWith(PRIMARY) -> "primary:" + path.removePrefix(PRIMARY)
            path.startsWith("/storage/") -> path.removePrefix("/storage/").replaceFirst('/', ':')
            else -> null
        }

        private fun digest(vararg parts: String): String {
            val hash = MessageDigest.getInstance("SHA-256")
            for (part in parts) part.encodeToByteArray().let { hash.update(ByteBuffer.allocate(4).putInt(it.size).array()); hash.update(it) }
            return hash.digest().joinToString("") { "%02x".format(it) }
        }
    }

    @OptIn(UnstableApi::class)
    override suspend fun shrink(from: File, to: File, kbps: Int): Boolean {
        val (length, rate) = withContext(Dispatchers.IO) { about(from) } ?: return false
        // Making it a little smaller isn't worth what it costs in sound and battery.
        if (from.length() * 8 / length < kbps * WORTH) return false
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { waiting ->
                val encoder = DefaultEncoderFactory.Builder(context).setRequestedAudioEncoderSettings(AudioEncoderSettings.Builder().setBitrate(kbps * 1000).build()).build()
                val transformer = Transformer.Builder(context).setAudioMimeType(MimeTypes.AUDIO_AAC).setEncoderFactory(encoder)
                    // Else it leaves 400 KB of room at the start of every file.
                    .setMuxerFactory(InAppMp4Muxer.Factory().setAttemptStreamableOutputEnabled(false)).addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, result: ExportResult) { if (waiting.isActive) waiting.resume(true) }
                    // The watch then gets it as it is.
                    override fun onError(composition: Composition, result: ExportResult, failure: ExportException) { if (waiting.isActive) waiting.resume(false) }
                }).build()
                // Phones make AAC of no more than 48 kHz.
                val slower = if (rate > 48_000) listOf<AudioProcessor>(SonicAudioProcessor().apply { setOutputSampleRateHz(48_000) }) else emptyList()
                // The cover in the file would count as a picture track.
                transformer.start(EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(from))).setRemoveVideo(true).setEffects(Effects(slower, emptyList())).build(), to.path)
                waiting.invokeOnCancellation { context.mainExecutor().execute { transformer.cancel() } }
            }
        }
    }

    /** The length in milliseconds and the sample rate; null when Android can't read the file. */
    private fun about(file: File): Pair<Long, Int>? {
        val reader = MediaMetadataRetriever()
        return try {
            reader.setDataSource(file.path)
            fun number(key: Int) = reader.extractMetadata(key)?.toLongOrNull()
            number(MediaMetadataRetriever.METADATA_KEY_DURATION)?.takeIf { it > 0 }?.let { it to (if (Build.VERSION.SDK_INT >= 31) number(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toInt() else null).let { rate -> rate ?: 0 } }
        } catch (_: RuntimeException) { null } finally { reader.release() }
    }

    private fun Context.mainExecutor() = ContextCompat.getMainExecutor(this)

    companion object {
        val PERMISSION = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        private const val WORTH = 1.25
        private const val PRIMARY = "/storage/emulated/0/"
    }
}
