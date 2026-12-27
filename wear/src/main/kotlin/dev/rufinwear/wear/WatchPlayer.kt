package dev.rufinwear.wear

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.concurrent.futures.await
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.amr.AmrExtractor
import androidx.media3.extractor.flac.FlacExtractor
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.ogg.OggExtractor
import androidx.media3.extractor.ts.AdtsExtractor
import androidx.media3.extractor.wav.WavExtractor
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionToken
import androidx.media3.ui.WearUnsuitableOutputPlaybackSuppressionResolverListener
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.rufinwear.protocol.Command
import dev.rufinwear.protocol.Playback
import dev.rufinwear.protocol.Repeat
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Row
import dev.rufinwear.protocol.Status
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** [playback] as it was at the moment [at], on the clock that also runs while the watch sleeps. */
data class Playing(val playback: Playback, val at: Long)

/** The player on the watch itself, for the songs saved here. It is called from the main thread. */
interface WatchPlayer {
    /** What it plays, in the words the phone uses for what that plays; null while it has nothing. */
    val playback: StateFlow<Playing?>
    fun play(songs: List<SavedSong>, start: Int, shuffle: Boolean)
    fun command(command: Command)
    fun pause()
    /** The songs in the order they play, so shuffled when that is on. */
    fun queue(): Reply.QueueRows
}

/** Plays through [PlaybackService], which goes on without the app. */
class SessionPlayer(private val context: Context, private val saved: Saved) : WatchPlayer, Player.Listener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val steps = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private val now = MutableStateFlow<Playing?>(null)
    override val playback: StateFlow<Playing?> = now

    private var controller: MediaController? = null
    private var connecting: Job? = null
    private var sleep: AlarmManager.OnAlarmListener? = null
    /** How many songs in a row could not be played. */
    private var failed = 0
    /** Counts down, so that its queues are never taken for the phone's. */
    private var revision = -1L

    private fun with(action: (MediaController) -> Unit) {
        controller?.takeIf { it.isConnected }?.let { return action(it) }
        val before = connecting?.takeIf { it.isActive }
        connecting = scope.launch {
            before?.join()
            val player = controller?.takeIf { it.isConnected } ?: try { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java)))
                .setListener(object : MediaController.Listener {
                    override fun onDisconnected(gone: MediaController) { if (controller == gone) { controller = null; now.value = null } }
                }).buildAsync().await().also { it.addListener(this@SessionPlayer); controller = it; tell(it) }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                Log.w("RufinWear", "The watch's player did not start", failure)
                return@launch
            }
            action(player)
        }
    }

    override fun play(songs: List<SavedSong>, start: Int, shuffle: Boolean) = with { player ->
        val items = songs.map { song ->
            MediaItem.Builder().setMediaId(song.uri).setMediaMetadata(MediaMetadata.Builder().setTitle(song.title).setArtist(song.artist)
                .setArtworkUri(song.art?.takeIf(saved::hasCover)?.let { Uri.fromFile(saved.coverFile(it)) })
                .setExtras(Bundle().apply { putString(ART, song.art) }).build()).build()
        }
        failed = 0
        player.shuffleModeEnabled = shuffle
        // Shuffled, it starts anywhere, unless a song was picked.
        player.setMediaItems(items, if (shuffle && start == 0) items.indices.random() else start, C.TIME_UNSET)
        player.prepare()
        player.play()
    }

    override fun pause() { controller?.pause() }

    override fun command(command: Command) = with { player ->
        when (command) {
            Command.PlayPause -> if (player.playWhenReady && player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE && player.playbackState != Player.STATE_ENDED) player.pause() else {
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition(0)
                // Asked again, so that the way to the headphones opens again.
                player.pause(); player.play()
            }
            Command.Next -> player.seekToNext()
            Command.Previous -> player.seekToPrevious()
            // Until a song is loaded its length isn't known.
            is Command.SeekBy -> if (player.duration != C.TIME_UNSET) player.seekTo((player.currentPosition + command.ms).coerceIn(0, player.duration.coerceAtLeast(0)))
            is Command.SeekTo -> player.seekTo(command.ms)
            is Command.Volume -> {
                val level = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                val exact = command.value.coerceIn(0f, 1f) * steps
                // A small turn still moves it: the watch has few steps.
                val to = exact.roundToInt().let { if (it == level && exact > level + 0.1f) it + 1 else if (it == level && exact < level - 0.1f) it - 1 else it }
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, to.coerceIn(0, steps), 0)
                tell(player)
            }
            is Command.Shuffle -> player.shuffleModeEnabled = command.on
            is Command.SetRepeat -> player.repeatMode = when (command.mode) { Repeat.Off -> Player.REPEAT_MODE_OFF; Repeat.All -> Player.REPEAT_MODE_ALL; Repeat.One -> Player.REPEAT_MODE_ONE }
            is Command.Jump -> { order(player).getOrNull(command.position)?.let { player.seekToDefaultPosition(it) }; player.play() }
            // Only while the song is still where the screen showed it.
            is Command.QueueRemove -> order(player).getOrNull(command.position)?.takeIf { player.getMediaItemAt(it).mediaId == command.uri }?.let(player::removeMediaItem)
            is Command.QueueMove -> {
                if (order(player).getOrNull(command.position)?.let { player.getMediaItemAt(it).mediaId } != command.uri) return@with
                settle(player)
                val to = command.before ?: player.mediaItemCount
                player.moveMediaItem(command.position, if (to > command.position) to - 1 else to)
            }
            is Command.Sleep -> {
                sleep?.let(alarms::cancel)
                // An alarm, since the watch's processor may sleep while its sound chip plays, and a plain wait would sleep with it.
                sleep = if (command.minutes <= 0) null else AlarmManager.OnAlarmListener { sleep = null; controller?.pause(); controller?.let(::tell) }.also {
                    alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + command.minutes * 60_000L, "sleep timer", it, null)
                }
                tell(player)
            }
            is Command.AutoDj, is Command.Favorite -> Unit
        }
    }

    override fun queue(): Reply.QueueRows {
        val player = controller ?: return Reply.QueueRows(emptyList(), 0, null, 0)
        val order = order(player)
        return Reply.QueueRows(order.mapIndexed { place, index ->
            val item = player.getMediaItemAt(index)
            Row("q$place", item.mediaMetadata.title?.toString().orEmpty(), item.mediaMetadata.artist?.toString().orEmpty(), item.art, uri = item.mediaId)
        }, 0, order.indexOf(player.currentMediaItemIndex).takeIf { it >= 0 }, order.size)
    }

    /** Makes the order that shuffling gave the plain one, since a song has no place of its own to be moved to in that. */
    private fun settle(player: Player) {
        if (!player.shuffleModeEnabled) return
        val rest = (0 until player.mediaItemCount).toMutableList()
        order(player).forEachIndexed { place, index ->
            val from = place + rest.indexOf(index)
            if (from != place) player.moveMediaItem(from, place)
            rest.remove(index)
        }
        player.shuffleModeEnabled = false
    }

    /** The order of the songs in a timeline, shuffled or not. It is asked for at every event of the player. */
    private class Ordered(val songs: Timeline, val shuffled: Boolean, val order: List<Int>)
    private var ordered: Ordered? = null

    private fun order(player: Player): List<Int> {
        val songs = player.currentTimeline
        val shuffled = player.shuffleModeEnabled
        ordered?.takeIf { it.songs === songs && it.shuffled == shuffled }?.let { return it.order }
        return read(player).also { ordered = Ordered(songs, shuffled, it) }
    }

    private fun read(player: Player): List<Int> {
        val songs = player.currentTimeline
        return generateSequence(songs.getFirstWindowIndex(player.shuffleModeEnabled).takeIf { it != C.INDEX_UNSET }) { index ->
            songs.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled).takeIf { it != C.INDEX_UNSET }
        }.toList()
    }

    private val MediaItem.art get() = mediaMetadata.extras?.getString(ART)

    override fun onTimelineChanged(timeline: Timeline, reason: Int) { if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) revision-- }
    override fun onShuffleModeEnabledChanged(on: Boolean) { revision-- }
    override fun onEvents(player: Player, events: Player.Events) = tell(player)
    override fun onIsPlayingChanged(isPlaying: Boolean) { if (isPlaying) failed = 0 }
    /** A file that can't be played, or was removed meanwhile, doesn't end the rest. When none can, a repeated queue would go round for ever. */
    override fun onPlayerError(error: PlaybackException) {
        val player = controller ?: return
        if (++failed < player.mediaItemCount && player.hasNextMediaItem()) { player.seekToNextMediaItem(); player.prepare() }
    }

    private fun tell(player: Player) {
        val item = player.currentMediaItem
        val at = SystemClock.elapsedRealtime()
        val told = if (item == null) null else Playback(
            status = when {
                player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED -> Status.Paused
                player.playWhenReady && player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE -> Status.Playing
                else -> Status.Paused
            },
            loading = player.playWhenReady && player.playbackState == Player.STATE_BUFFERING,
            title = item.mediaMetadata.title?.toString().orEmpty(), artist = item.mediaMetadata.artist?.toString().orEmpty(),
            uri = item.mediaId, art = item.art,
            positionMs = player.currentPosition.coerceAtLeast(0), durationMs = player.duration.takeIf { it != C.TIME_UNSET } ?: 0,
            volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / steps,
            shuffle = player.shuffleModeEnabled,
            repeat = when (player.repeatMode) { Player.REPEAT_MODE_ALL -> Repeat.All; Player.REPEAT_MODE_ONE -> Repeat.One; else -> Repeat.Off },
            canSeek = player.duration != C.TIME_UNSET, sleeping = sleep != null,
            queuePosition = order(player).indexOf(player.currentMediaItemIndex).takeIf { it >= 0 }, queueTotal = player.mediaItemCount, queueRevision = revision,
        )
        // With its moment: a song that starts over, or a line sung again, is at the very place that was told before.
        if (told == null) now.value = null else if (now.value?.tells(told, at) != true) now.value = Playing(told, at)
    }

    private companion object { const val ART = "art" }
}

/** Whether [other], true at the moment [now], is only what this is by then. */
internal fun Playing.tells(other: Playback, now: Long): Boolean {
    val moved = if (playback.status == Status.Playing && !playback.loading) now - at else 0
    return playback.copy(positionMs = other.positionMs) == other && abs(playback.positionMs + moved - other.positionMs) < CLOSE
}

/** Too little for the eye, in milliseconds. */
private const val CLOSE = 200L

/** For each kind of file a song comes in, tried in this order. */
@OptIn(UnstableApi::class)
internal fun songReaders(): Array<Extractor> = arrayOf(FlacExtractor(), WavExtractor(), FragmentedMp4Extractor(FragmentedMp4Extractor.FLAG_READ_MFRA_FOR_SEEK_MAP), Mp4Extractor(),
    AmrExtractor(), OggExtractor(), MatroskaExtractor(), AdtsExtractor(), Mp3Extractor())

/** Plays the songs that are saved on the watch, as the media app of the system's controls. */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        // Songs only: left to itself, the player brings along all it needs for video, subtitles and streams.
        val player = ExoPlayer.Builder(this,
            { handler, _, sound, _, _ -> arrayOf(MediaCodecAudioRenderer(this, MediaCodecSelector.DEFAULT, handler, sound)) },
            ProgressiveMediaSource.Factory(FileDataSource.Factory(), ::songReaders))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            // Never out loud on the wrist unless the person chose the speaker.
            .setSuppressPlaybackOnUnsuitableOutput(true)
            .setDeviceVolumeControlEnabled(true)
            .build()
        // Lets the watch's sound chip decode, and its processor sleep meanwhile, where it can do that without gaps between songs.
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setAudioOffloadPreferences(
            AudioOffloadPreferences.Builder().setAudioOffloadMode(AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED).setIsGaplessSupportRequired(true).build()).build()
        // Opens the system's choice of headphones when there are none.
        player.addListener(WearUnsuitableOutputPlaybackSuppressionResolverListener(this))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        session = MediaSession.Builder(this, player).setSessionActivity(open).setCallback(object : MediaSession.Callback {
            /** An item comes with the song's name in Rufin; its file is known only here. */
            override fun onAddMediaItems(session: MediaSession, controller: MediaSession.ControllerInfo, items: List<MediaItem>): ListenableFuture<List<MediaItem>> =
                Futures.immediateFuture(items.map { it.buildUpon().setUri(Uri.fromFile((application as App).saved.audio(it.mediaId))).build() })
        }).build()
    }

    /** For this app and the system's media controls, and no other app. */
    override fun onGetSession(controller: MediaSession.ControllerInfo) = session.takeIf { controller.isTrusted || controller.packageName == packageName }

    override fun onDestroy() {
        session?.run { player.release(); release() }
        session = null
        super.onDestroy()
    }
}
