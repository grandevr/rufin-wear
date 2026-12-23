package dev.rufinwear.relay

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/**
 * Moves within the song of a paired device. Rufin Connect takes only a place in the song to go to, and doesn't tell
 * where a playing song is. Rufin's offer to continue a device's queue here does say where it stopped, so the device
 * pauses for the moment it takes to read that.
 */
internal class PeerSeek(private val client: RufinClient, private val tracker: StateTracker,
    private val control: suspend (peer: String, command: String, millis: Long?) -> Unit) {
    private val one = Mutex()

    /** Where the last skip went, which is enough to go on from for a moment. */
    private class Place(val peer: String, val title: String?, val ms: Long) { val at = System.nanoTime() }
    private var last: Place? = null

    fun forget() { last = null }

    suspend fun by(peer: String, ms: Long) = one.withLock {
        val before = client.get("/api/connect")
        val session = before.list("sessions").firstOrNull { it.text("device") == peer } ?: throw IllegalStateException("Nothing is playing there")
        val title = session.text("title")
        val duration = session.obj("track")?.obj("metadata")?.long("duration_millis") ?: 0
        suspend fun go(from: Long) {
            val target = (from + ms).coerceAtLeast(0)
            if (duration > 0 && target >= duration) { last = null; control(peer, "next", null) }
            else { control(peer, "seek", target); last = Place(peer, title, target) }
        }
        if (!tracker.plays(peer, before)) return@withLock go(before.offer(peer)?.position() ?: run {
            quiet()
            control(peer, "play", null)
            stop(peer, null)
        })
        last?.let {
            val since = (System.nanoTime() - it.at) / 1_000_000
            if (it.peer == peer && it.title == title && since < RECENT) return@withLock go(it.ms + since)
        }
        quiet()
        tracker.hold(peer, true)
        try {
            go(stop(peer, before.offer(peer)?.text("key")))
        } finally {
            withContext(NonCancellable) {
                try { control(peer, "play", null); tracker.tell(peer, true, client.get("/api/connect")) } finally { tracker.hold(peer, false) }
            }
        }
    }

    /** Rufin makes no offer while it plays itself. */
    private fun quiet() { if (tracker.playing) throw IllegalStateException("Pause your phone first to skip there") }

    /** Pauses [peer] and tells where; [known] is the offer from before. */
    private suspend fun stop(peer: String, known: String?): Long {
        control(peer, "pause", null)
        return withTimeoutOrNull(PATIENCE) {
            while (true) {
                val offer = client.get("/api/connect").offer(peer)
                if (offer != null && offer.text("key") != known) return@withTimeoutOrNull offer.position()
                delay(LOOK)
            }
            @Suppress("UNREACHABLE_CODE") null
        } ?: throw IllegalStateException("Rufin didn't tell its position")
    }

    private fun JsonObject.offer(peer: String) = obj("continuation")?.takeIf { it.text("device") == peer }

    private companion object {
        const val PATIENCE = 3_000L
        const val LOOK = 40L
        const val RECENT = 4_000L
    }
}

/** The place an offer such as "Song · Artist · at 1:47" ends with. */
internal fun JsonObject.position(): Long? = text("subtitle")?.let { subtitle ->
    Regex("""(\d+):(\d\d)(?!\d)""").findAll(subtitle).lastOrNull()?.destructured?.let { (minutes, seconds) -> (minutes.toLong() * 60 + seconds.toLong()) * 1000 }
}
