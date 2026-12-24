package dev.rufinwear.wear

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeRight
import dev.rufinwear.protocol.Command
import dev.rufinwear.protocol.Node
import dev.rufinwear.protocol.Playback
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.Row
import dev.rufinwear.protocol.State
import dev.rufinwear.protocol.Status
import dev.rufinwear.wear.ui.RemoteApp
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A phone that answers late, oddly, or with less than it was asked for. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w228dp-h228dp-small-notlong-round-watch-xhdpi")
class EdgeCasesTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ambient = MutableStateFlow(false)
    @After fun close() = scope.cancel()

    private open class Phone : PhoneLink {
        val asked = CopyOnWriteArrayList<Request>()
        @Volatile var state = State(1, Playback(Status.Playing, "Song", "Artist", uri = "song", durationMs = 180_000, canSeek = true, volume = 0.5f))
        open suspend fun answer(request: Request): Reply = when (request) {
            is Request.Watch -> { if (request.since == state.revision) delay(200); Reply.Current(state) }
            else -> Reply.Done
        }
        override suspend fun ask(request: Request): Reply { asked += request; return answer(request) }
        override suspend fun openOnPhone() = Unit
    }

    private fun show(phone: Phone): RemoteModel {
        val model = RemoteModel(phone, Settings(RuntimeEnvironment.getApplication()), Pins(RuntimeEnvironment.getApplication()))
        scope.launch { model.follow(ambient) }
        ui.setContent { RemoteApp(model, false) }
        await("Song")
        return model
    }
    private fun await(text: String) = try {
        ui.waitUntil(10_000) { Thread.sleep(20); ui.waitForIdle(); ui.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }
    } catch (failure: ComposeTimeoutException) {
        throw AssertionError("No $text, but " + ui.onAllNodes(hasText("", substring = true)).fetchSemanticsNodes().map { it.config.getOrNull(SemanticsProperties.Text) }, failure)
    }
    private fun scrollTo(text: String) { ui.onAllNodes(hasScrollAction()).onLast().performScrollToNode(hasText(text)); ui.waitForIdle() }
    private fun open(title: String) {
        ui.onAllNodes(isRoot()).onFirst().performTouchInput { swipeRight() }; ui.waitForIdle()
        scrollTo(title); ui.onAllNodes(hasText(title)).onFirst().performClick(); ui.waitForIdle()
    }
    private fun back() { ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }; ui.waitForIdle() }

    @Test fun `a page with nothing to show does not end the list, nor shift the next`() {
        val phone = object : Phone() {
            override suspend fun answer(request: Request) = if (request !is Request.Browse) super.answer(request) else when (request.offset) {
                0 -> Reply.Page(emptyList(), true)
                request.limit -> Reply.Page(listOf(Row("a", "First")), true)
                else -> Reply.Page(listOf(Row("b", "Second")), false)
            }
        }
        show(phone); open("Genres"); await("First"); await("Second")
        assertEquals(listOf(0, 25, 50), phone.asked.filterIsInstance<Request.Browse>().map { it.offset })
    }

    @Test fun `the way back from an album leads to the same place, after a double tap too`() {
        val phone = object : Phone() {
            override suspend fun answer(request: Request) = if (request !is Request.Browse) super.answer(request) else when (val node = request.node) {
                Node.Albums -> Reply.Page((request.offset until request.offset + request.limit).map { Row("$it", "Album $it", open = Node.Album(it.toLong())) }, request.offset < 100)
                else -> Reply.Page(listOf(Row("t", "Track of ${(node as Node.Album).id}")), false)
            }
        }
        show(phone); open("Albums"); await("Album 0")
        for (near in listOf(20, 40, 60)) { ui.waitUntil(5_000) { Thread.sleep(20); runCatching { scrollTo("Album $near") }.isSuccess } }
        ui.onAllNodes(hasText("Album 60")).onFirst().performTouchInput { click(); advanceEventTime(60); click() }
        await("Track of 60")
        val reads = phone.asked.count { it is Request.Browse && it.node == Node.Albums }
        back()
        ui.onAllNodes(hasText("Album 60")).onFirst().assertIsDisplayed()
        assertEquals("the list was not read again", reads, phone.asked.count { it is Request.Browse && it.node == Node.Albums })
    }

    @Test fun `a quick turn of the crown ends where the finger did`() {
        val phone = object : Phone() {
            override suspend fun answer(request: Request): Reply {
                val volume = ((request as? Request.Do)?.command as? Command.Volume)?.value ?: return super.answer(request)
                delay(150)
                state = state.copy(revision = state.revision + 1, playback = state.playback.copy(volume = volume))
                return Reply.Done
            }
        }
        val model = show(phone)
        var lowest = 1f
        for (turn in 1..8) {
            ui.onAllNodes(isRoot()).onFirst().performRotaryScrollInput { rotateToScrollVertically(40f) }; ui.waitForIdle()
            val now = model.now.value.playback.volume!!
            assertTrue("it went back from $lowest to $now", turn == 1 || now > lowest)
            lowest = now
            Thread.sleep(60)
        }
        val end = model.now.value.playback.volume!!
        assertEquals(0.82f, end, 0.01f)
        fun sent() = phone.asked.mapNotNull { ((it as? Request.Do)?.command as? Command.Volume)?.value }
        try { ui.waitUntil(5_000) { Thread.sleep(20); ui.waitForIdle(); phone.state.playback.volume == end } } catch (failure: ComposeTimeoutException) { throw AssertionError("$end, but ${sent()}", failure) }
        val sent = sent()
        assertEquals(sent.sorted(), sent)
    }

    @Test fun `a seek past the end stays in the song`() {
        val phone = Phone(); val model = show(phone)
        ui.runOnUiThread { model.seekTo(180_000) }
        ui.waitUntil(5_000) { Thread.sleep(20); ui.waitForIdle(); phone.asked.any { it is Request.Do } }
        assertEquals(Command.SeekTo(178_000), (phone.asked.first { it is Request.Do } as Request.Do).command)
    }

    /** The color on the ring, [turn] of the way round from the top. */
    private fun ring(turn: Double): Int {
        repeat(12) { Thread.sleep(30); ui.mainClock.advanceTimeBy(100); ui.waitForIdle() }
        val button = ui.onAllNodes(hasContentDescription("Pause")).onFirst().fetchSemanticsNode().boundsInRoot
        // The button is 22 dp smaller than the ring's square, and the ring's line lies just inside that square.
        val radius = button.width / 2 + (11 - 2.5f) * 2
        val view = (ui.onAllNodes(isRoot()).onLast().fetchSemanticsNode().root as ViewRootForTest).view
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        ui.runOnUiThread { view.draw(Canvas(image)) }
        return image.getPixel((button.center.x + radius * sin(turn * 2 * PI)).toInt(), (button.center.y - radius * cos(turn * 2 * PI)).toInt())
    }
    private fun bright(color: Int) = Color.red(color) + Color.green(color) + Color.blue(color) > 450

    @Test fun `the ring follows a song of another length`() {
        val phone = Phone()
        phone.state = phone.state.copy(playback = phone.state.playback.copy(status = Status.Playing, positionMs = 45_000, durationMs = 180_000))
        show(phone)
        assertTrue("a quarter in", bright(ring(0.1)) && !bright(ring(0.6)))
        phone.state = State(2, phone.state.playback.copy(title = "Short", uri = "short", positionMs = 45_000, durationMs = 60_000))
        await("Short")
        assertTrue("three quarters in", bright(ring(0.6)))
    }

    @Test fun `a loading song spins the ring and stands still`() {
        val phone = Phone()
        phone.state = phone.state.copy(playback = phone.state.playback.copy(loading = true, positionMs = 0))
        val model = show(phone)
        ui.onAllNodes(hasContentDescription("Loading")).assertCountEquals(1)
        Thread.sleep(1_200)
        assertEquals(0L, model.now.value.position(model.clock()))
        phone.state = phone.state.copy(revision = 2, playback = phone.state.playback.copy(loading = false))
        ui.waitUntil(5_000) { Thread.sleep(20); ui.waitForIdle(); ui.onAllNodes(hasContentDescription("Loading")).fetchSemanticsNodes().isEmpty() }
    }

    @Test fun `a finger on the ring shows where it would go, and the progress stays`() {
        val phone = object : Phone() {
            override suspend fun answer(request: Request): Reply {
                val to = ((request as? Request.Do)?.command as? Command.SeekTo)?.ms ?: return super.answer(request)
                state = state.copy(revision = state.revision + 1, playback = state.playback.copy(positionMs = to))
                return Reply.Done
            }
        }
        phone.state = phone.state.copy(playback = phone.state.playback.copy(status = Status.Playing, positionMs = 45_000))
        show(phone)
        val button = ui.onAllNodes(hasContentDescription("Pause")).onFirst().fetchSemanticsNode().boundsInRoot
        val radius = button.width / 2 + 17
        fun at(turn: Double) = button.center + Offset((radius * sin(turn * 2 * PI)).toFloat(), (-radius * cos(turn * 2 * PI)).toFloat())
        val before = ring(0.5)
        assertTrue("nothing there yet", !bright(before))
        val screen = ui.onAllNodes(isRoot()).onFirst()
        screen.performTouchInput { down(at(0.3)); for (step in 1..10) moveTo(at(0.3 + step * 0.04)) }
        val preview = ring(0.5)
        assertNotEquals("a paler stretch ahead", before, preview)
        assertNotEquals("and not the color of what has played", ring(0.1), preview)
        screen.performTouchInput { up() }
        assertTrue("it went there", bright(ring(0.5)))
    }

    @Test fun `the crown belongs to the screen in front`() {
        val phone = Phone(); show(phone)
        val screen = ui.onAllNodes(isRoot()).onFirst()
        fun turn() { screen.performRotaryScrollInput { rotateToScrollVertically(200f) }; ui.waitForIdle(); Thread.sleep(300); ui.waitForIdle() }
        fun volumes() = phone.asked.count { (it as? Request.Do)?.command is Command.Volume }
        screen.performTouchInput { swipeDown(startY = bottom * 0.15f, endY = bottom * 0.8f) }; await("Playback")
        turn(); assertEquals("over the menu it scrolls", 0, volumes())
        back(); ui.waitUntil(5_000) { Thread.sleep(20); ui.waitForIdle(); ui.onAllNodes(hasContentDescription("Pause")).fetchSemanticsNodes().isNotEmpty() }
        turn(); ui.waitUntil(5_000) { Thread.sleep(20); ui.waitForIdle(); volumes() > 0 }
    }

    @Test fun `a raised wrist shows at once what plays now`() {
        val phone = Phone()
        val model = show(phone)
        ambient.value = true; Thread.sleep(600)
        phone.state = phone.state.copy(revision = 2, playback = phone.state.playback.copy(title = "Another"))
        Thread.sleep(600)
        assertEquals("Song", model.now.value.playback.title)
        ambient.value = false
        ui.waitUntil(2_000) { Thread.sleep(20); model.now.value.playback.title == "Another" }
    }
}
