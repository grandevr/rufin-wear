package dev.rufinwear.relay

import dev.rufinwear.protocol.Playback
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.State
import dev.rufinwear.protocol.Status
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** Follows Rufin's event streams while a watch asks for the state, and stops when it no longer does. */
internal class StateTracker(private val client: RufinClient, private val host: Host, private val scope: CoroutineScope) {
    /** What was read last: the state with the moment its position was true, or why there is none. */
    private data class Known(val state: State?, val at: Long, val problem: Reply.Failed?,
        /** The position as Rufin told it and when that was new, and whether it may be from a while before [at]. */ val told: Long? = null, val toldAt: Long = 0, val rough: Boolean = false)

    private val known = MutableStateFlow(Known(null, 0, null))
    private var job: Job? = null
    /** Until when Rufin is followed, unless a watch asks again. */
    @Volatile private var until = 0L
    private val outputChecks = Channel<Unit>(Channel.CONFLATED)
    private val doubts = Channel<Unit>(Channel.CONFLATED)
    /** When Rufin last told the playback. */
    @Volatile private var heard = 0L

    /** Whether the phone plays through another device, whose volume is Rufin's to set. */
    val casting get() = known.value.state?.playback?.castingTo != null

    val queueRevision get() = known.value.state?.playback?.queueRevision

    /** Waits for a queue other than the one of [revision]: Rufin says yes to a change before it makes it. */
    suspend fun awaitQueue(revision: Long?) {
        withTimeoutOrNull(QUEUE_WAIT) { known.first { it.state != null && it.state.playback.queueRevision != revision } }
    }

    val playing get() = known.value.state?.playback?.status == Status.Playing

    /** Devices that pause for a moment, only to be read. */
    private val held = MutableStateFlow(emptySet<String>())
    fun hold(peer: String, on: Boolean) { held.update { if (on) it + peer else it - peer } }

    /** What a paired device was told to do last. */
    private class Told(val playing: Boolean, val title: String?, val offer: String?, val at: Long)

    private val told = MutableStateFlow(emptyMap<String, Told>())

    /**
     * Notes that [peer] was told to play or to pause. Rufin records that with the next change of its queue, seconds or
     * a minute later, and until then goes on telling the opposite.
     */
    fun tell(peer: String, playing: Boolean, connect: JsonObject) {
        told.update { it + (peer to Told(playing, connect.title(peer), connect.obj("continuation")?.text("key"), now())) }
        if (known.value.state != null) update { it.with(connect, Unit) }
    }

    /** Whether [peer] plays, by what Rufin tells or by what the device was told since. */
    fun plays(peer: String, connect: JsonObject): Boolean {
        if (peer in held.value) return true
        val reported = connect.session(peer)?.flag("playing") == true
        val told = told.value[peer] ?: return reported
        // Another song, or a new offer to continue there, is news of its own.
        val offer = connect.obj("continuation")?.takeIf { it.text("device") == peer }?.text("key")
        val fresh = told.playing && offer != null && offer != told.offer
        // One that comes right after is still about the pause before.
        val settling = now() - told.at < SETTLE
        val news = reported == told.playing || connect.title(peer) != told.title || (fresh && !settling)
        if (news || fresh) this.told.update {
            if (it[peer] !== told) it else if (news) it - peer else it + (peer to Told(true, told.title, offer, told.at))
        }
        return if (news) reported else told.playing
    }

    private fun JsonObject.session(peer: String) = list("sessions").firstOrNull { it.text("device") == peer }
    private fun JsonObject.title(peer: String) = session(peer)?.text("title")

    /** Follows Rufin for a while. One request alone, as from a tile, isn't followed by others the way those of the open app are. */
    @Synchronized
    fun keep(open: Boolean) {
        until = maxOf(until, now() + if (open) IDLE else BRIEF)
        if (job?.isActive != true) job = scope.launch { follow() }
    }

    @Synchronized
    fun stop() { job?.cancel(); end() }

    /** Whether no watch asks any more. A request that comes at that very moment starts the next [follow]. */
    @Synchronized
    private fun ended(): Boolean = (now() >= until).also { if (it) end() }

    private fun end() {
        job = null
        until = 0
        known.value = Known(null, 0, null)
        host.release()
    }

    /** Lets go of a Rufin that something else woke, unless a watch is being served, which needs it still. */
    @Synchronized
    fun releaseIfIdle() { if (job?.isActive != true) host.release() }

    /** Something was asked of Rufin, which its stream should tell about in a moment. */
    fun expectNews() { doubts.trySend(Unit) }

    fun outputChanged() { outputChecks.trySend(Unit) }

    suspend fun next(since: Long, waitMs: Long): Reply {
        val asked = now()
        // Without a state yet, the first read decides: it takes the time a sleeping Rufin needs to start.
        val patience = if (known.value.state == null && known.value.problem == null) maxOf(waitMs, FIRST_WAIT) else waitMs
        withTimeoutOrNull(patience.coerceAtMost(MAX_WAIT)) {
            known.first { it.problem != null || (it.state != null && it.state.revision != since) }
        }
        val current = known.value
        current.problem?.let { return it }
        val state = current.state ?: return failed(Unreachable(IllegalStateException("No state yet")), host)
        return Reply.Current(state.copy(playback = state.playback.at(current.at)), now() - asked, current.rough)
    }

    /** The playback as it is now, when its position was true at [then]. */
    private fun Playback.at(then: Long) = if (status != Status.Playing || loading || live) this
        else copy(positionMs = (positionMs + (now() - then)).let { if (durationMs > 0) it.coerceAtMost(durationMs) else it })

    private suspend fun follow() {
        var attempts = 0
        while (!ended()) {
            try {
                read { attempts = 0 }
            } catch (failure: Throwable) {
                failure.rethrowCancellation()
                if (failure is Unreachable) host.wake()
                // Rufin takes a few seconds to start, and its streams end whenever its Controller restarts.
                if (failure !is Unreachable || attempts++ >= START_ATTEMPTS) known.value = Known(null, 0, failed(failure, host))
            }
            // One that stays away is asked less often.
            delay(if (attempts > START_ATTEMPTS) SELDOM_RETRY else RETRY)
        }
    }

    /** Reads the state and follows it until a stream ends or no watch asks any more. */
    private suspend fun read(started: () -> Unit) = coroutineScope {
        val asked = async { client.get("/api/connect") }
        val offered = async {
            // 404 on a Rufin without output choice.
            val outputs = try { client.get("/api/outputs") } catch (_: Refused) { null }
            (outputs != null) to if (outputs != null) receiver(outputs) else castingTo(false)
        }
        // The playback last, as its position is of the moment it was read.
        val connect = asked.await()
        val (offersOutputs, casting) = offered.await()
        val playback = client.get("/api/playback")
        heard = now()
        // Rufin renews it twice a second, so asked in between it is a little old.
        update(true, rough = true) { it.with(playback).with(connect, Unit).copy(outputs = offersOutputs).let { s -> s.copy(playback = s.playback.copy(castingTo = casting)) } }
        started()
        val children = listOf(
            launch { followPlayback() },
            launch { client.events("/api/connect/events", "connect").collect { text -> val json = parse(text); update { it.with(json, Unit) } } },
            launch {
                for (check in outputChecks) {
                    val name = castingTo(offersOutputs)
                    update { it.copy(playback = it.playback.copy(castingTo = name)) }
                    delay(OUTPUT_PAUSE)
                }
            },
            launch { doubt() },
            launch { host.volume?.level?.collect { update { it } } },
        )
        launch {
            while (now() < until) {
                withTimeoutOrNull(until - now()) { select { children.take(2).forEach { it.onJoin {} } }; true } ?: continue
                break
            }
            children.forEach { it.cancel() }
        }
    }

    /**
     * Asks for the playback when the stream should have told something and didn't: a while after a command, and when a
     * song that plays has gone silent. Whatever holds the stream up, the watch is right again soon after.
     */
    private suspend fun doubt() {
        while (true) {
            val asked = withTimeoutOrNull(if (playing) SILENT else QUIET) { doubts.receive() } != null
            val since = now()
            if (asked) delay(ANSWERED)
            if (if (asked) heard >= since else now() - heard < SILENT) continue
            val playback = client.get("/api/playback")
            // The stream was faster after all, and what was read may be from before that.
            if (heard < since) update(true, rough = true) { it.with(playback) }
        }
    }

    /** Rufin tells the playback twice a second while it plays, and mostly only its position is new. That is read without the rest. */
    private suspend fun followPlayback() {
        var last: String? = null
        var checked = 0L
        client.events("/api/playback/events", "playback").collect { text ->
            heard = now()
            val at = text.indexOf(POSITION)
            val end = (at + POSITION.length).let { from -> (from until text.length).firstOrNull { !text[it].isDigit() } ?: text.length }
            val position = if (at < 0 || text.lastIndexOf(POSITION) != at) null else text.substring(at + POSITION.length, end).toLongOrNull()
            val rest = if (position == null) null else text.removeRange(at, end)
            if (rest != null && rest == last) update(true) { it.copy(playback = it.playback.copy(positionMs = position!!)) }
            else { val json = parse(text); update(true) { it.with(json) } }
            // Where it plays isn't told here. A change of that mostly comes with another one.
            if (rest == null || rest != last || now() - checked > OUTPUT_AGE) { checked = now(); outputChecks.trySend(Unit) }
            last = rest
        }
    }

    private fun parse(text: String) = Json.parseToJsonElement(text).jsonObject

    private suspend fun castingTo(offersOutputs: Boolean): String? =
        if (offersOutputs) receiver(client.get("/api/outputs"))
        else client.get("/api/playback/outputs").text("casting")

    private fun receiver(json: JsonObject) = outputs(json).firstOrNull { it.selected && it.kind != "local" }?.name

    private fun State.with(json: JsonObject): State = copy(playback = playback(json).copy(castingTo = playback.castingTo))
    private fun State.with(json: JsonObject, @Suppress("UNUSED_PARAMETER") connect: Unit): State = copy(
        phoneName = json.obj("settings")?.text("name").orEmpty(),
        connectOn = json.obj("settings")?.flag("enabled") == true,
        peers = peers(json).map { it.copy(playing = plays(it.id, json)) },
    )

    /** Takes a change in, whose position is of now when [played]; the revision moves only when the watch would show something else. */
    @Synchronized
    private fun update(played: Boolean = false, rough: Boolean = false, change: (State) -> State) {
        val before = known.value
        val old = before.state ?: State(revision = FIRST_REVISION.also { lastRevision = maxOf(lastRevision, it) })
        val at = now()
        val changed = change(old)
        // A change that brought no new playback keeps the position it had. So does one that repeats the last position of a
        // song that plays on: Rufin tells of other changes with the position it noted before.
        val repeated = played && before.state != null && changed.playback.positionMs == before.told && old.playback.moves() && changed.playback.moves() && changed.playback.uri == old.playback.uri &&
            at - before.toldAt < RENEWED
        val told = if (played) changed.playback.positionMs else before.told
        val fresh = if ((!played || repeated) && before.state != null) changed.copy(playback = changed.playback.at(before.at)) else changed
        val phone = host.volume?.takeIf { fresh.playback.castingTo == null }
        val next = if (phone == null) fresh else fresh.copy(playback = fresh.playback.copy(volume = phone.level.value))
        val expected = old.playback.at(before.at).positionMs
        val moved = abs(expected - next.playback.positionMs) > JUMP
        val same = before.state != null && !moved && next.still() == old.still()
        val revision = if (same) old.revision else ++lastRevision
        known.value = Known(next.copy(revision = revision), at, null, told, if (played && !repeated) at else before.toldAt, if (played && !repeated) rough && next.playback.moves() else before.rough)
    }

    private var lastRevision = 0L

    private fun Playback.moves() = status == Status.Playing && !loading

    private fun State.still() = copy(revision = 0, playback = playback.copy(positionMs = 0))

    private fun now() = System.nanoTime() / 1_000_000

    private companion object {
        /** Starts at the clock, so a watch that remembers an older relay's revision never takes it for this one's. */
        val FIRST_REVISION = System.currentTimeMillis()
        const val IDLE = 45_000L
        const val BRIEF = 10_000L
        const val RETRY = 700L
        const val SELDOM_RETRY = 3_000L
        const val POSITION = "\"position_ms\":"
        const val OUTPUT_AGE = 15_000L
        const val SETTLE = 1_500L
        const val START_ATTEMPTS = 8
        const val FIRST_WAIT = 9_000L
        const val MAX_WAIT = 20_000L
        /** How far off the watch's idea of the position may be before it is told: lyrics show even a little. */
        const val JUMP = 200L
        /** Within this Rufin notes a new position while a song plays; one that stands longer is stuck. */
        const val RENEWED = 800L
        /** How long a playing song's stream may say nothing, and how often a paused one is looked at. */
        const val SILENT = 3_000L
        const val QUIET = 15_000L
        /** Within this a command shows in the stream. */
        const val ANSWERED = 700L
        const val QUEUE_WAIT = 1_500L
        const val OUTPUT_PAUSE = 2_000L
    }
}
