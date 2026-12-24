package dev.rufinwear.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.rufinwear.protocol.Node
import dev.rufinwear.protocol.Playable
import dev.rufinwear.protocol.Problem
import dev.rufinwear.protocol.Quality
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.Row
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What saving is up to, for the screen. */
data class Saving(val title: String = "", val share: Float? = null, val trouble: Trouble? = null, val full: Boolean = false)

/** A way to the music server that doesn't lead over the phone. */
interface Shortcut {
    /** Opens it; false where there is none. */
    suspend fun open(): Boolean
    fun connect(url: URL): HttpURLConnection
    fun close()
}

/** The watch's own Wi-Fi, many times as fast as Bluetooth. The system keeps it off until it is asked for. */
class Wifi(context: Context) : Shortcut {
    private val networks = context.getSystemService(ConnectivityManager::class.java)
    private var held: ConnectivityManager.NetworkCallback? = null
    @Volatile private var network: Network? = null

    override suspend fun open(): Boolean = suspendCancellableCoroutine { waiting ->
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(found: Network) { network = found; if (waiting.isActive) waiting.resume(true) }
            override fun onUnavailable() { if (waiting.isActive) waiting.resume(false) }
            override fun onLost(lost: Network) { if (network == lost) network = null }
        }
        held = callback
        waiting.invokeOnCancellation { close() }
        // It also need not lead to the internet: the server can be at home.
        val wanted = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        networks.requestNetwork(wanted, callback, PATIENCE)
    }

    override fun connect(url: URL) = (network ?: throw IOException("The Wi-Fi is gone")).openConnection(url) as HttpURLConnection

    override fun close() {
        network = null
        held?.let { runCatching { networks.unregisterNetworkCallback(it) } }
        held = null
    }

    private companion object { const val PATIENCE = 15_000 }
}

/** Brings what [saved] is missing to the watch: over its Wi-Fi where that reaches the music server, and through the phone otherwise. */
class Saver(private val link: PhoneLink, private val saved: Saved, private val quality: () -> Quality, private val shortcut: Shortcut) {
    enum class Outcome { Done, Later, Stopped }

    val progress = MutableStateFlow<Saving?>(null)

    @Volatile var running = false
        private set

    /** Whether the shortcut is worth a try, in this run. */
    private var direct: Boolean? = null

    private val one = Mutex()

    /** One run at a time: a run that was stopped may still be on its way out when the next one starts. */
    suspend fun run(): Outcome = one.withLock { bring() }

    private suspend fun bring(): Outcome {
        direct = null
        running = true
        // What Rufin had a problem with, such as a playlist that is gone by now. The rest doesn't wait for it.
        val passed = HashSet<String>()
        var problem: Trouble? = null
        suspend fun pass(key: String, work: suspend () -> Unit) = try { work() } catch (failure: TroubleException) {
            if ((failure.trouble as? Trouble.Rufin)?.problem != Problem.Failed) throw failure
            passed += key
            problem = failure.trouble
        }
        try {
            saved.ready()
            while (true) {
                val contents = saved.contents.value
                val list = contents.lists.firstOrNull { it.unread && it.key !in passed }
                val song = contents.missing.firstOrNull { it.uri !in passed }
                when {
                    list != null -> pass(list.key) { read(list) }
                    song == null -> {
                        saved.clearDrafts()
                        progress.value = problem?.let { Saving(trouble = it) }
                        return if (problem == null) Outcome.Done else Outcome.Later
                    }
                    saved.room == 0L -> { progress.value = Saving(full = true); return Outcome.Stopped }
                    else -> pass(song.uri) { get(song) }
                }
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) { progress.value = null; throw failure }
            val trouble = failure.trouble()
            progress.value = Saving(trouble = trouble)
            return if (trouble is Trouble.Rufin && trouble.problem in setOf(Problem.NoMusicServer, Problem.NotApproved)) Outcome.Stopped else Outcome.Later
        } finally {
            running = false
            shortcut.close()
        }
    }

    private suspend fun read(list: SavedList) {
        progress.value = Saving(list.title)
        val page = list.what as? Playable.Page ?: return saved.fill(list.key, emptyList())
        // An artist's page lists albums.
        val node = page.node.let { if (it is Node.Artist) Node.ArtistSongs(it.id) else it }
        val rows = ArrayList<Row>()
        do {
            val next = link.get(Request.Browse(node, rows.size, PAGE, page.query)) as Reply.Page
            rows += next.rows
        } while (next.more && next.rows.isNotEmpty())
        list.art?.let { cover(it) }
        saved.fill(list.key, rows)
    }

    private suspend fun get(song: SavedSong) {
        progress.value = Saving(song.title)
        val quality = quality()
        saved.clearDrafts()
        val draft = saved.draft(song.uri)
        try {
            // The words and the cover first: a song counts as here once its audio is.
            extras(song)
            if (!directly(song, quality, draft)) overPhone(song, quality, draft)
        } catch (failure: TroubleException) {
            if ((failure.trouble as? Trouble.Rufin)?.problem != Problem.SongRefused) throw failure
            draft.delete()
            return saved.refuse(song.uri)
        }
        saved.keep(song.uri, draft)
    }

    private suspend fun extras(song: SavedSong) {
        song.art?.let { cover(it) }
        if (saved.hasLyrics(song.uri)) return
        try {
            saved.keepLyrics(song.uri, link.get(Request.SongLyrics(song.uri)) as Reply.Lyrics)
        } catch (failure: TroubleException) {
            // A song without its words is still worth having, but not one without a phone or a sign-in.
            val problem = (failure.trouble as? Trouble.Rufin)?.problem ?: throw failure
            if (problem == Problem.NoMusicServer || problem == Problem.MusicServerAway) throw failure
        }
    }

    private suspend fun cover(art: String) {
        if (saved.hasCover(art)) return
        val image = try { (link.get(Request.Art(art, COVER)) as Reply.Image).bytes } catch (failure: TroubleException) {
            if (failure.trouble !is Trouble.Rufin) throw failure
            return
        }
        if (image.isNotEmpty()) saved.keepCover(art, image)
    }

    /** Whether the song came over the watch's own Wi-Fi. */
    private suspend fun directly(song: SavedSong, quality: Quality, draft: File): Boolean {
        if (direct == false) return false
        // Files on a share or on the phone have no address of their own.
        val url = URL((link.get(Request.SongLink(song.uri, quality)) as Reply.Link).url.ifEmpty { return false })
        if (direct == null) direct = shortcut.open()
        if (direct == false) return false
        return try {
            runInterruptible(Dispatchers.IO) { load(song, url, draft) }
        } catch (_: IOException) {
            // It may only be in reach of the phone, over a VPN for one. The rest takes that way too.
            shortcut.close()
            direct = false
            false
        }.also { if (!it) draft.delete() }
    }

    private fun load(song: SavedSong, url: URL, draft: File): Boolean {
        val connection = shortcut.connect(url).apply { connectTimeout = 6_000; readTimeout = 40_000; instanceFollowRedirects = true }
        try {
            val type = connection.contentType.orEmpty()
            // The sign-in page of a public Wi-Fi is no song, nor is what the server says when it has none. The phone finds out.
            if (connection.responseCode != 200 || type.startsWith("text/") || type.startsWith("application/json") || type.startsWith("application/xml")) return false
            val total = connection.contentLengthLong
            connection.inputStream.use { from -> draft.outputStream().use { to ->
                val buffer = ByteArray(65_536)
                var size = 0L
                while (true) {
                    if (Thread.interrupted()) throw InterruptedException()
                    val read = from.read(buffer)
                    if (read < 0) break
                    to.write(buffer, 0, read)
                    size += read
                    if (total > 0) progress.value = Saving(song.title, (size * 100 / total) / 100f)
                }
                return size > 0
            } }
        } finally { connection.disconnect() }
    }

    private suspend fun overPhone(song: SavedSong, quality: Quality, draft: File) {
        draft.delete()
        var copy: Long? = null
        var quiet = 0
        var lost = 0
        while (true) {
            val part = try { link.get(Request.SongPart(song.uri, quality, draft.length())) as Reply.Part } catch (failure: TroubleException) {
                // Bluetooth has its gaps, and most are short.
                if (failure.trouble is Trouble.Rufin || ++lost == GAPS) throw failure
                delay(GAP)
                continue
            }
            lost = 0
            // The phone started over, so this does as well.
            if (copy != null && copy != part.copy) { copy = null; draft.delete(); continue }
            copy = part.copy
            if (part.bytes.isNotEmpty()) FileOutputStream(draft, true).use { it.write(part.bytes) }
            if (part.last) return
            quiet = if (part.bytes.isEmpty()) quiet + 1 else 0
            if (quiet == QUIET) throw TroubleException(Trouble.Rufin(Problem.MusicServerAway, ""))
            if (part.bytes.isEmpty()) delay(500)
        }
    }

    private companion object {
        const val PAGE = 60
        /** Enough for the player's whole background. */
        const val COVER = 320
        /** Minutes: the phone may first fetch a long song and make it smaller. It tells by itself when that fails. */
        const val QUIET = 40
        const val GAPS = 4
        const val GAP = 2_000L
    }
}

/** Runs the [Saver] with the screen off too, and again later when the phone was away. */
class SaveWork(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        // Android refuses it for work that starts again by itself in the background, which then simply has less time.
        try { setForeground(getForegroundInfo()) } catch (_: IllegalStateException) { }
        val app = applicationContext as App
        var outcome: Saver.Outcome
        // Something may have been added just as it finished.
        do outcome = app.saver.run() while (outcome == Saver.Outcome.Done && app.saved.contents.value.busy)
        return if (outcome == Saver.Outcome.Later) Result.retry() else Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val context = applicationContext
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.saving_channel), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.saving).setOngoing(true)
            .setContentTitle(context.getString(R.string.saving)).setContentIntent(open).build()
        return ForegroundInfo(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    companion object {
        private const val CHANNEL = "saving"
        private const val NOTIFICATION = 7
        private const val NAME = "save"

        /** Starts at once, in place of a run that waits for its next try. */
        fun start(context: Context) {
            val work = OneTimeWorkRequestBuilder<SaveWork>().setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, work)
        }
        fun stop(context: Context) { WorkManager.getInstance(context).cancelUniqueWork(NAME) }
    }
}
