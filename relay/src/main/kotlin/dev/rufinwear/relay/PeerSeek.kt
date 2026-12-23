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

    suspend fun by(peer: String, ms: Long) = one.withLock {
        val before = client.get("/api/connect")
        val session = before.list("sessions").firstOrNull { it.text("device") == peer } ?: throw IllegalStateException("Nothing is playing there")
        // Rufin makes no such offer while it plays itself.
        if (tracker.playing) throw IllegalStateException("Pause your phone first to skip there")
        val playing = session.flag("playing")
        if (playing) tracker.hold(peer)
        try {
            val known = before.offer(peer)
            val at = if (!playing && known != null) known.position() else {
                if (!playing) control(peer, "play", null)
                control(peer, "pause", null)
                withTimeoutOrNull(PATIENCE) {
                    var offer = client.get("/api/connect").offer(peer)
                    while (offer == null || offer.text("key") == known?.text("key")) { delay(LOOK); offer = client.get("/api/connect").offer(peer) }
                    offer.position()
                }
            } ?: throw IllegalStateException("Rufin didn't tell its position")
            val target = (at + ms).coerceAtLeast(0)
            val duration = session.obj("track")?.obj("metadata")?.long("duration_millis") ?: 0
            if (duration > 0 && target >= duration) control(peer, "next", null) else control(peer, "seek", target)
        } finally {
            if (playing) withContext(NonCancellable) {
                try { control(peer, "play", null) } finally { tracker.release(peer) }
            }
        }
    }

    private fun JsonObject.offer(peer: String) = obj("continuation")?.takeIf { it.text("device") == peer }

    private companion object {
        const val PATIENCE = 3_000L
        const val LOOK = 40L
    }
}

/** The place an offer such as "Song · Artist · at 1:47" ends with. */
internal fun JsonObject.position(): Long? = text("subtitle")?.let { subtitle ->
    Regex("""(\d+):(\d\d)(?!\d)""").findAll(subtitle).lastOrNull()?.destructured?.let { (minutes, seconds) -> (minutes.toLong() * 60 + seconds.toLong()) * 1000 }
}
