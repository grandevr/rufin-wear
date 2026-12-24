package dev.rufinwear.wear

import android.os.SystemClock
import dev.rufinwear.protocol.Playback
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.State
import dev.rufinwear.protocol.Status
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** Where the watch takes the song to be, when messages are long under way. The clock moves only as they do. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SongTimeTest {
    /** Plays from the start of the test on. After a long wait the answer is [late]; one right after another takes [quick] each way. */
    private class Phone(val late: Long, val quick: Long, val polls: Int, val tellsHeld: Boolean = true) : PhoneLink {
        private val started = SystemClock.elapsedRealtime()
        fun truth() = 20_000 + SystemClock.elapsedRealtime() - started
        val asked = CopyOnWriteArrayList<Request.Watch>()
        val done = CompletableDeferred<Unit>()
        override suspend fun ask(request: Request): Reply {
            if (request !is Request.Watch) return Reply.Done
            if (asked.count { it.waitMs > 0 } == polls && request.waitMs > 0) { done.complete(Unit); awaitCancellation() }
            asked += request
            go(quick)
            val held = if (request.since == 0L) 0L else request.waitMs
            go(held)
            val reply = Reply.Current(State(7, Playback(Status.Playing, "Slow Tide", uri = "tide", positionMs = truth(), durationMs = 900_000)), held.takeIf { tellsHeld })
            go(if (held > 0 || asked.size == 1) late else quick)
            return reply
        }
        private fun go(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(ms))
        override suspend fun openOnPhone() = Unit
    }

    /** How far off the watch is once [phone] was asked as often as it wants. */
    private fun off(phone: Phone): Long {
        val model = RemoteModel(phone, Settings(RuntimeEnvironment.getApplication()), Pins(RuntimeEnvironment.getApplication()), nothingSaved())
        val scope = CoroutineScope(Dispatchers.Default)
        scope.launch { model.follow(MutableStateFlow(false)) }
        runBlocking { withTimeout(10_000) { phone.done.await() } }
        return (model.now.value.position(model.clock()) - phone.truth()).also { scope.cancel() }
    }

    @Test fun `a message that was late does not make the lyrics late`() {
        for (polls in 1..4) {
            val off = off(Phone(late = 1_500, quick = 60, polls))
            assertTrue("$off ms off after $polls", abs(off) <= 100)
        }
    }

    @Test fun `a slow connection is asked no more than it helps`() {
        val phone = Phone(late = 400, quick = 400, polls = 4)
        val off = off(phone)
        assertTrue("$off ms off", abs(off) <= 100)
        assertEquals("one question more, at most two", true, phone.asked.count { it.waitMs == 0L } <= 2)
    }

    @Test fun `a phone app from before still tells the time`() {
        val off = off(Phone(late = 200, quick = 60, polls = 3, tellsHeld = false))
        assertTrue("$off ms off", abs(off) <= 200)
    }
}
