package dev.rufinwear.wear

import android.os.SystemClock
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.rufinwear.protocol.Command
import dev.rufinwear.protocol.LyricsState
import dev.rufinwear.protocol.Mode
import dev.rufinwear.protocol.Node
import dev.rufinwear.protocol.Output
import dev.rufinwear.protocol.Peer
import dev.rufinwear.protocol.Playable
import dev.rufinwear.protocol.Playback
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.Row
import dev.rufinwear.protocol.State
import dev.rufinwear.protocol.Status
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What the watch knows: the phone's state, and which device its buttons act on. */
data class Remote(
    val state: State? = null,
    val trouble: Trouble? = null,
    /** The paired device that is controlled; the phone when null. */
    val target: String? = null,
    /** When [state] was true, on the watch's own clock: the two clocks never have to agree. */
    val at: Long = 0,
    /** By how much [at] may be off, as nobody can tell how a message's time splits between the way there and back. */
    val blur: Long = 0,
    /** The volume last set for a paired device. Rufin Connect doesn't say what it is before that. */
    val peerVolume: Map<String, Float> = emptyMap(),
    /** Where the song of a paired device is, once the person tapped the line of its lyrics that is sung. */
    val place: Place? = null,
    /** What the watch plays itself, and when that was told. */
    val own: Playback? = null,
    val ownAt: Long = 0,
) {
    /** Whether the buttons act on the watch's own player. */
    val onWatch: Boolean get() = target == WATCH

    /** What plays from a queue this app can show: the watch's own, or the phone's. */
    val playing: Playback? get() = if (onWatch) own else state?.playback

    val peer: Peer? get() = target?.let { id -> state?.peers?.firstOrNull { it.id == id } }

    /** What the player shows, for the phone and for a paired device alike. */
    val playback: Playback get() = peer?.let {
        Playback(if (it.playing) Status.Playing else if (it.hasSession) Status.Paused else Status.Stopped,
            title = it.title, artist = it.artist, art = it.art, volume = peerVolume[it.id])
    } ?: playing ?: Playback()

    /** What plays, as far as its lyrics go; null when nothing does. */
    val song: Song? get() = playback.title.takeIf { it.isNotEmpty() }?.let { Song(target.takeIf { peer != null || onWatch }, if (peer != null) peer?.uri else playback.uri, it) }

    val sings get() = playback.status == Status.Playing && !playback.loading

    /** Where the lyrics are; null for a paired device whose place in the song isn't known. */
    fun lyricsPosition(now: Long): Long? = if (peer == null) position(now) else place?.takeIf { it.song == song }?.at(now)

    /** Keeps [place] true: it stands while that device pauses, and is gone with its song. */
    fun placed(now: Long): Remote = when {
        place == null || peer == null -> this
        place.song != song -> copy(place = null)
        place.runs != sings -> copy(place = Place(place.song, place.at(now), now, sings))
        else -> this
    }

    /** Whether there is anything new to show after [before], other than the time that passed. */
    fun tellsMoreThan(before: Remote): Boolean {
        val (old, new) = (before.state ?: return true) to (state ?: return true)
        fun Remote.phonePosition() = copy(target = null).position(at)
        val drift = abs(phonePosition() - before.copy(target = null).position(at))
        return drift > DRIFT || new.copy(playback = new.playback.copy(positionMs = old.playback.positionMs)) != old || copy(state = before.state, at = before.at, blur = before.blur) != before
    }

    /**
     * This with the position of [before] when that one is known at least as well and the two may well be the same. A
     * message that was long under way would otherwise move the lyrics.
     */
    fun steadiedBy(before: Remote): Remote {
        val (old, new) = (before.state?.playback ?: return this) to (state ?: return this)
        fun Playback.moves() = status == Status.Playing && !loading
        if (!old.moves() || !new.playback.moves() || old.uri != new.playback.uri || old.title != new.playback.title || before.blur > blur) return this
        val expected = before.copy(target = null).position(at)
        if (abs(expected - new.playback.positionMs) > before.blur + blur + DRIFT) return this
        return copy(state = new.copy(playback = new.playback.copy(positionMs = expected)), blur = before.blur)
    }

    fun position(now: Long): Long = playback.run {
        if (status != Status.Playing || loading || durationMs <= 0) positionMs else (positionMs + now - if (onWatch) ownAt else at).coerceIn(0, durationMs)
    }

    companion object {
        /** The [target] that is the watch itself; a paired device's id is a long key. */
        const val WATCH = "watch"

        /** How far off a position may be before it is set right. */
        private const val DRIFT = 100L
    }
}

/** What makes a queue another queue: what is in it, and in which order. */
data class Order(val revision: Long, val total: Int, val shuffle: Boolean)

val Playback.order get() = Order(queueRevision, queueTotal, shuffle)

/** [edited] while it shows a change that Rufin has not made yet. */
data class Queued(val order: Order?, val rows: Reply.QueueRows, val edited: Boolean = false)

/** The queue with the row at [index] taken out. */
fun Reply.QueueRows.without(index: Int): Reply.QueueRows {
    val position = first + index
    return copy(rows = rows.filterIndexed { at, _ -> at != index }, current = current?.let { if (position < it) it - 1 else it }, total = total - 1)
}

/** The queue with the row at [from] put where the one at [to] is. */
fun Reply.QueueRows.moved(from: Int, to: Int): Reply.QueueRows {
    val (old, new) = first + from to first + to
    val now = current?.let { if (it == old) new else if (old < it && new >= it) it - 1 else if (old > it && new <= it) it + 1 else it }
    return copy(rows = rows.toMutableList().apply { add(to, removeAt(from)) }, current = now)
}

/** Whether [position] is in these rows with some around it, as far as the queue has them. */
private fun Reply.QueueRows.reaches(position: Int?): Boolean {
    if (position == null) return false
    val last = first + rows.lastIndex
    return position in first..last && (first == 0 || position - first >= AROUND) && (last >= total - 1 || last - position >= AROUND)
}

private const val AROUND = 20

/** Keys that stay with a song when others around it move, also for a song that is in the queue twice. */
private fun List<Row>.keyed(): List<Row> {
    val seen = HashMap<String?, Int>()
    return map { row -> row.copy(key = "${seen.merge(row.uri, 1, Int::plus)} ${row.uri ?: row.key}") }
}

data class Song(val peer: String?, val uri: String?, val title: String)

/** [song] was at [ms] at the moment [since], and goes on from there when it [runs]. */
data class Place(val song: Song, val ms: Long, val since: Long, val runs: Boolean) {
    fun at(now: Long) = if (runs) ms + now - since else ms
}

/** What the watch has of its own: the songs saved on it, their player, and the work of saving. */
class OnWatch(val saved: Saved, val player: WatchPlayer, val saving: StateFlow<Saving?>,
    /** Where the covers the phone sent are kept; null to keep none. */ val covers: File? = null, val save: () -> Unit)

class RemoteModel(private val link: PhoneLink, val settings: Settings, val pins: Pins, private val own: OnWatch) : ViewModel() {
    val saved get() = own.saved
    val saving get() = own.saving

    /** The queue as it was last read, with the order it was read in. It shows at once when it is opened again. */
    var queued by mutableStateOf<Queued?>(null)
        private set

    private var queueOpened = false
    private val queueReads = Mutex()

    private val remote = MutableStateFlow(Remote())
    val now: StateFlow<Remote> = remote.asStateFlow()

    /** One line for the person: what an action did or why it failed. */
    private val notices = Channel<String>(Channel.CONFLATED)
    val notice = notices

    /** Follows the phone for as long as it runs, which is while the app shows. */
    suspend fun follow(ambient: StateFlow<Boolean>) {
        var failed = 0
        // How well the position was known when more questions last didn't help.
        var settled = 0L
        while (true) {
            val since = remote.value.takeIf { it.trouble == null }?.state?.revision ?: 0
            read(Request.Watch(since, WAIT))
            // The answer to a long wait finds the radio asleep and comes late. One right after it is quick, and tells the time better.
            repeat(SHARPEN_TRIES) {
                if (!ambient.value && remote.value.run { trouble == null && !onWatch && blur > SHARP && blur != settled && state?.playback?.status == Status.Playing }) read(Request.Watch())
            }
            settled = remote.value.blur
            val lost = remote.value.trouble != null
            failed = if (lost) failed + 1 else 0
            if (lost) delay(if (failed > GAP_TRIES && !ambient.value) SELDOM_RETRY else RETRY)
            // A raised wrist wants to see what plays now. A gap in the connection may be over in a moment, but not a phone that is away.
            if (ambient.value && (!lost || failed > GAP_TRIES || remote.value.onWatch)) withTimeoutOrNull(AMBIENT_PAUSE) { ambient.first { !it } }
        }
    }

    /** Counts what the person did, and when they last turned the volume. */
    private var acts = 0
    private var turnedAt = -VOLUME_SETTLES

    private suspend fun read(request: Request.Watch) = try {
        val actsBefore = acts
        val sent = clock()
        val reply = link.get(request) as Reply.Current
        val told = reply.state
        // What the phone didn't hold the question for was spent on the way, there and back.
        val arrived = clock()
        val way = reply.heldMs?.let { (arrived - sent - it).coerceAtLeast(0) / 2 } ?: 0
        val blur = if (reply.rough) maxOf(way, ROUGH) else way
        remote.update {
            // Nothing new, and from before the last tap: what that tap showed stays.
            if (acts != actsBefore && told.revision == it.state?.revision) return@update it.copy(trouble = null)
            // While the volume turns, the phone is always a step behind.
            val turned = it.state?.playback?.volume?.takeIf { clock() - turnedAt < VOLUME_SETTLES }
            val state = if (turned == null || told.playback.volume == null) told else told.copy(playback = told.playback.copy(volume = turned))
            // A device that left the profile can't be the one controlled.
            val now = it.copy(state = state, trouble = null, at = arrived - way, blur = blur, target = it.target?.takeIf { id -> id == Remote.WATCH || state.peers.any { peer -> peer.id == id } }).placed(clock()).steadiedBy(it)
            // What says the same as before is left as it is, so nothing is drawn again for it.
            if (now.tellsMoreThan(it)) now else it
        }
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        remote.update { it.copy(trouble = failure.trouble()) }
    }

    private var confirm: Job? = null

    /** Shows [guess] at once, does [action], and then reads what came of it. */
    private fun act(guess: (Remote) -> Remote = { it }, done: String? = null, action: suspend () -> Unit) {
        acts++
        remote.update { guess(it) }
        viewModelScope.launch {
            try {
                action()
                done?.let(notices::trySend)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                notices.trySend(failure.trouble().line())
            }
            // The state follows by itself; this only takes back a guess that turned out wrong.
            confirmSoon()
        }
    }

    private fun confirmSoon() {
        confirm?.cancel()
        confirm = viewModelScope.launch { delay(CONFIRM); read(Request.Watch()) }
    }

    private fun guess(change: Playback.() -> Playback): (Remote) -> Remote = { remote ->
        remote.state?.let { state ->
            val here = state.playback.copy(positionMs = remote.copy(target = null).position(clock()))
            val changed = here.change()
            // The phone does it a moment later, so what it tells next counts more.
            val moved = changed.positionMs != here.positionMs || changed.status != here.status
            remote.copy(state = state.copy(playback = changed), at = clock(), blur = if (moved) maxOf(remote.blur, ROUGH) else remote.blur)
        } ?: remote
    }

    private fun command(command: Command, change: (Playback.() -> Playback)? = null) {
        val target = remote.value.target
        if (target == Remote.WATCH) return own.player.command(command)
        act(if (change != null && target == null) guess(change) else { it -> it }) { link.get(Request.Do(command, target)) }
    }

    fun playPause() {
        val peer = remote.value.peer
        if (peer == null) return command(Command.PlayPause) { copy(status = if (status == Status.Playing) Status.Paused else Status.Playing) }
        act({ it.copy(state = it.state?.copy(peers = it.state.peers.map { p -> if (p.id == peer.id) p.copy(playing = !p.playing) else p })).placed(clock()) }) {
            link.get(Request.Do(Command.PlayPause, peer.id))
        }
    }

    fun next() = command(Command.Next)
    fun previous() = command(Command.Previous)
    fun seekBy(ms: Long) = command(Command.SeekBy(ms)) { copy(positionMs = (positionMs + ms).coerceIn(0, maxOf(0, durationMs))) }

    /** Goes to [ms], or just before the end: a finger that slips past it means the end of this song, not the next one. */
    fun seekTo(ms: Long) {
        val to = ms.coerceIn(0, maxOf(0, remote.value.playback.durationMs - BEFORE_END))
        command(Command.SeekTo(to)) { copy(positionMs = to) }
    }

    /** Goes to the line of the lyrics that starts at [ms]. On a paired device that also tells where its song is. */
    fun sing(ms: Long) {
        val peer = remote.value.peer ?: return seekTo(ms)
        fun here(it: Remote, since: Long = clock()) = it.song?.let { song -> it.copy(place = Place(song, ms, since, it.sings)) } ?: it
        act({ here(it) }) {
            val sent = clock()
            link.get(Request.Do(Command.SeekTo(ms), peer.id))
            // The device went there about halfway between the tap and the answer.
            val there = (sent + clock()) / 2
            remote.update { if (it.peer?.id == peer.id) here(it, there) else it }
        }
    }

    private val words = LruCache<Song, Reply.Lyrics>(12)
    fun lyricsAtHand(song: Song): Reply.Lyrics? = words[song]

    /** The lyrics of [song], which Rufin may still be looking for. */
    suspend fun lyrics(song: Song): Reply.Lyrics {
        if (song.peer == Remote.WATCH) return (withContext(Dispatchers.IO) { song.uri?.let(saved::lyrics) } ?: Reply.Lyrics(LyricsState.None)).also { words.put(song, it) }
        repeat(LYRICS_TRIES) {
            val lyrics = link.get(Request.Lyrics(song.peer)) as Reply.Lyrics
            // Right after a change of song they can still be those of the one before.
            if (lyrics.state != LyricsState.Loading && (song.uri == null || lyrics.uri == null || lyrics.uri == song.uri)) {
                if (lyrics.state != LyricsState.None) words.put(song, lyrics)
                return lyrics
            }
            delay(LYRICS_AGAIN)
        }
        return Reply.Lyrics(LyricsState.None)
    }

    /** What a long press on the skip buttons does. Another device shows no progress, so a notice tells that it moved. */
    fun skip(forward: Boolean) {
        val seconds = settings.skipSeconds
        val ms = seconds * if (forward) 1_000L else -1_000L
        val peer = remote.value.peer ?: return seekBy(ms)
        act({ it.copy(place = it.place?.run { copy(ms = (ms + seconds * if (forward) 1_000L else -1_000L).coerceAtLeast(0)) }) }, done = "${if (forward) "+" else "−"}$seconds seconds") { link.get(Request.Do(Command.SeekBy(ms), peer.id)) }
    }
    fun shuffle(on: Boolean) = command(Command.Shuffle(on)) { copy(shuffle = on) }
    fun repeat(mode: dev.rufinwear.protocol.Repeat) = command(Command.SetRepeat(mode)) { copy(repeat = mode) }
    fun autoDj(on: Boolean) = command(Command.AutoDj(on)) { copy(autoDj = on) }
    fun sleep(minutes: Int) = command(Command.Sleep(minutes)) { copy(sleeping = minutes > 0) }

    /** Plays the song at [position] of the queue, once the changes before it are made: they move the songs. */
    fun jump(position: Int) {
        if (remote.value.onWatch) return own.player.command(Command.Jump(position))
        val target = remote.value.target
        act { editOrder.withLock { link.get(Request.Do(Command.Jump(position), target)) } }
    }
    fun favorite() {
        if (remote.value.onWatch) return
        val playing = remote.value.state?.playback ?: return
        val uri = playing.uri ?: return
        command(Command.Favorite(uri, !playing.favorite)) { copy(favorite = !favorite) }
    }

    /** The volume to send next, and to which device. A newer one takes the place of one still waiting, and none overtakes another. */
    private val volumes = Channel<Pair<Float, String?>>(Channel.CONFLATED)

    init {
        viewModelScope.launch { followOwn() }
        viewModelScope.launch { keepQueue() }
        viewModelScope.launch {
            for ((level, target) in volumes) {
                try { link.get(Request.Do(Command.Volume(level), target)) } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    notices.trySend(failure.trouble().line())
                }
                confirmSoon()
            }
        }
    }

    /** Moves the volume by [change] of its range; the last of many quick turns is what the phone gets. */
    fun turnVolume(change: Float) {
        val current = remote.value
        val level = ((current.playback.volume ?: if (current.target != null) PEER_START else return) + change).coerceIn(0f, 1f)
        setVolume(level)
    }

    fun setVolume(level: Float) {
        val target = remote.value.target
        if (target == Remote.WATCH) return own.player.command(Command.Volume(level))
        remote.update {
            if (target != null) it.copy(peerVolume = it.peerVolume + (target to level)) else guess { copy(volume = level) }(it)
        }
        if (target == null) turnedAt = clock()
        acts++
        volumes.trySend(level to target)
    }

    fun control(peer: String?) = remote.update { it.copy(target = peer) }

    /** The library plays on the phone, so that is what the player shows from then on. */
    fun play(what: Playable, mode: Mode = Mode.Replace, shuffle: Boolean = false) {
        if (mode == Mode.Replace) { own.player.pause(); control(null) }
        act(done = when (mode) { Mode.Replace -> null; Mode.Next -> "Plays next"; Mode.Append -> "Added to queue" }) {
            link.get(Request.Play(what, mode, shuffle))
        }
    }

    private suspend fun followOwn() {
        // An app that is opened while the watch plays shows that.
        if (own.player.playback.value?.playback?.status == Status.Playing) control(Remote.WATCH)
        own.player.playback.collect { playing ->
            remote.update { it.copy(own = playing?.playback, ownAt = playing?.at ?: 0, target = it.target.takeIf { target -> playing != null || target != Remote.WATCH }) }
        }
    }

    /** Plays [songs] on the watch, as far as they are here, from [start] on. */
    fun playHere(songs: List<SavedSong>, start: SavedSong? = null, shuffle: Boolean = false) {
        val here = songs.filter { it.here }
        if (here.isEmpty()) return
        own.player.play(here, start?.let(here::indexOf)?.coerceAtLeast(0) ?: 0, shuffle)
        control(Remote.WATCH)
    }

    /** Saves [row] to the watch, or takes it off again. */
    fun save(row: Row) {
        if (saved.holds(row)) { saved.remove(row); notices.trySend("Removed from watch"); return }
        saved.add(row); own.save()
        notices.trySend("Saving to watch")
    }

    fun saveAgain(key: String? = null) { key?.let(saved::renew); own.save() }

    fun takeOver(peer: Peer) = act(done = "Taken over") {
        link.get(Request.TakeOver(peer.id))
        control(null)
    }

    fun continueHere(peer: String) {
        own.player.pause()
        control(null)
        act(done = "Playing on phone") { link.get(Request.ContinueHere(peer)) }
    }

    fun choose(output: Output) = act(done = "Plays on ${output.name}") { link.get(Request.SetOutput(output)) }

    /** Puts [row] on the Favorites tile, or takes it off. */
    fun pin(row: Row) {
        if (pins.holds(row)) { pins.remove(row); notices.trySend("Removed from tile"); return }
        if (pins.full) { notices.trySend("The tile holds ${Pins.MOST}. Remove one first."); return }
        act(done = "Pinned. Add the Favorites tile to see it.") {
            val cover = row.art?.let { (link.get(Request.Art(it, FavoritesTile.COVER)) as Reply.Image).bytes }
            pins.add(row, cover)
        }
    }

    /** How many changes of the queue are on their way, and how many there were. */
    private var editing by mutableIntStateOf(0)
    private var edits = 0
    private val editOrder = Mutex()

    /** The row that was swiped away and can still be brought back. */
    var removing by mutableStateOf<String?>(null)
        private set
    private var removal: Job? = null

    /** Takes the row [key] out of the queue, unless [keepInQueue] comes soon. */
    fun removeFromQueue(key: String) {
        if (removing == key) return
        finishRemoval()
        removing = key
        removal = viewModelScope.launch { delay(UNDO); finishRemoval() }
    }

    fun keepInQueue(key: String) {
        if (removing != key) return
        removal?.cancel()
        removing = null
    }

    fun finishRemoval() {
        val key = removing ?: return
        removal?.cancel()
        removing = null
        editQueue(key) { queue, index ->
            queue.without(index) to Command.QueueRemove(queue.first + index, queue.rows[index].uri.orEmpty())
        }
    }

    /** Moves the row [key] by [steps] places, down when positive. */
    fun moveInQueue(key: String, steps: Int) = editQueue(key) { queue, index -> queue.move(index, index + steps) }

    /** Moves the row [key] to right after the song that plays. */
    fun playNextInQueue(key: String) = editQueue(key, "Plays next") { queue, index ->
        val current = (queue.current ?: return@editQueue null) - queue.first
        queue.move(index, if (index < current) current else current + 1)
    }

    private fun Reply.QueueRows.move(from: Int, to: Int): Pair<Reply.QueueRows, Command>? {
        if (to == from || to !in rows.indices) return null
        val before = first + if (to > from) to + 1 else to
        return moved(from, to) to Command.QueueMove(first + from, rows[from].uri.orEmpty(), before.takeIf { it < total })
    }

    /** Shows a change of the queue at once and then has Rufin make it. Each finds the queue as the one before left it. */
    private fun editQueue(key: String, done: String? = null, change: (Reply.QueueRows, Int) -> Pair<Reply.QueueRows, Command>?) {
        val before = queued ?: return
        val onWatch = remote.value.onWatch
        val playing = remote.value.playing
        val rows = if (before.edited || before.order != playing?.order) before.rows else before.rows.copy(current = playing?.queuePosition ?: before.rows.current)
        val index = rows.rows.indexOfFirst { it.key == key }.takeIf { it >= 0 } ?: return
        val (after, command) = change(rows, index) ?: return
        queued = Queued(before.order, after, edited = true)
        editing++
        edits++
        viewModelScope.launch {
            try {
                if (onWatch) own.player.command(command) else editOrder.withLock { link.get(Request.Do(command)) }
                done?.let(notices::trySend)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                notices.trySend(failure.trouble().line())
            }
            if (--editing > 0) return@launch
            // What Rufin made of it, with the state first: the queue is shown by the order the state tells.
            if (!onWatch) read(Request.Watch())
            repeat(QUEUE_TRIES) {
                if (editing > 0) return@launch
                try { return@launch readQueue() } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    // Until there is an answer the change shows as made, which it may not be.
                    delay(RETRY)
                }
            }
        }
    }

    /** What was played last, for the top of the library. */
    var recent by mutableStateOf<List<Row>>(emptyList())
        private set

    suspend fun readRecent() {
        try { recent = (link.get(Request.Browse(Node.Recent, limit = RECENT)) as Reply.Page).rows } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
        }
    }

    fun addToPlaylist(id: Long, name: String, uri: String) = act {
        val added = (link.get(Request.AddToPlaylist(id, uri)) as Reply.Added).count
        notices.trySend(if (added > 0) "Added to $name" else "Already in $name")
    }

    suspend fun readQueue() {
        queueOpened = true
        // One at a time, so an older answer never lands on a newer one.
        queueReads.withLock {
            val now = remote.value
            val editsBefore = edits
            val rows = if (now.onWatch) own.player.queue() else link.get(Request.Queue()) as Reply.QueueRows
            // One read while the queue was being changed may be from before that. The last change reads it again.
            if (editing == 0 && edits == editsBefore) queued = Queued(now.playing?.order, rows.copy(rows = rows.rows.keyed()))
        }
    }

    /** Keeps a queue that was opened before up to date, shown or not, so it is right the next time. */
    private suspend fun keepQueue() = remote.map { it.playing?.run { Triple(it.onWatch, order, queuePosition) } }.distinctUntilChanged().collectLatest {
        if (!queueOpened || editing > 0) return@collectLatest
        // The next song of the same queue, well within what was read.
        if (queued?.let { queue -> !queue.edited && queue.order == remote.value.playing?.order && queue.rows.reaches(it?.third) } == true) return@collectLatest
        // The one on the screen is of an order that is gone, so a gap in the connection doesn't end it.
        repeat(QUEUE_TRIES) {
            try { return@collectLatest readQueue() } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                delay(RETRY)
            }
        }
    }

    suspend fun outputs(): List<Output> = (link.get(Request.Outputs) as Reply.Outputs).outputs

    /** Plays [what] on [output], and from then on whatever the phone plays. */
    fun playOn(what: Playable, output: Output, shuffle: Boolean) {
        own.player.pause()
        control(null)
        act(done = "Plays on ${output.name}") { link.get(Request.PlayOn(what, output, shuffle)) }
    }

    fun openOnPhone() = act(done = "Look at your phone") { link.openOnPhone() }

    suspend fun ask(request: Request): Reply = link.get(request)

    private val covers = Covers(link, own.saved, viewModelScope, own.covers)

    suspend fun cover(key: String, size: Int): ImageBitmap? = covers.get(key, size)
    fun coverAtHand(key: String, size: Int): ImageBitmap? = covers.atHand(key, size)
    suspend fun seed(key: String, cover: ImageBitmap): Color? = covers.seed(key, cover)
    fun seedAtHand(key: String): Covers.Seed? = covers.seedAtHand(key)

    /** The first rows of the library's pages as they were, to show while they are read again. */
    private val pages = LruCache<Pair<Node, String>, Reply.Page>(24)
    fun pageAtHand(node: Node, query: String): Reply.Page? = pages[node to query]
    fun keepPage(node: Node, query: String, page: Reply.Page) {
        // A mix is named by its place on Home, which may hold another one by now.
        if (node != Node.Home && node !is Node.AddTo) pages.put(node to query, page)
    }

    /** Gets the covers of the song after this one, so they are here when it starts. */
    suspend fun prepareNext(vararg sizes: Int) {
        val playing = remote.value.playing
        val read = queued?.takeIf { !it.edited && !remote.value.onWatch && it.order == playing?.order && it.rows.reaches(playing?.queuePosition) }?.rows
        val queue = read?.copy(current = playing?.queuePosition) ?: try { link.get(Request.Queue(NEAR)) as Reply.QueueRows } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            return
        }
        val current = queue.current ?: return
        val art = queue.rows.getOrNull(current - queue.first + 1)?.art ?: return
        sizes.forEach { cover(art, it) }
    }

    fun clock() = SystemClock.elapsedRealtime()

    private companion object {
        const val WAIT = 10_000L

        /** A position known this well needs no second question. */
        const val SHARP = 150L
        const val SHARPEN_TRIES = 2
        /** How far a position may be off that Rufin noted a while ago, or that is a guess. */
        const val ROUGH = 500L

        /** How often a phone that doesn't answer is asked again soon. */
        const val GAP_TRIES = 4
        const val SELDOM_RETRY = 5_000L
        const val LYRICS_TRIES = 12
        const val LYRICS_AGAIN = 500L
        const val RETRY = 2_000L
        const val QUEUE_TRIES = 15
        /** The tracks before, now and after. */
        const val NEAR = 3
        const val AMBIENT_PAUSE = 20_000L
        const val CONFIRM = 1_500L
        const val BEFORE_END = 2_000L
        const val VOLUME_SETTLES = 1_200L

        /** How long a song that was swiped away can be brought back. */
        const val UNDO = 3_500L

        /** As many covers as fit side by side. */
        const val RECENT = 3

        /** Where the volume of a device that has not said its own starts: low, so nobody is startled. */
        const val PEER_START = 0.2f
    }
}

fun Throwable.trouble(): Trouble = (this as? TroubleException)?.trouble
    ?: Trouble.Rufin(dev.rufinwear.protocol.Problem.Failed, message.orEmpty())
