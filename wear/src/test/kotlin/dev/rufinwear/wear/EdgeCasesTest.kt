package dev.rufinwear.wear

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.TouchInjectionScope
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
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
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
        val model = RemoteModel(phone, Settings(RuntimeEnvironment.getApplication()), Pins(RuntimeEnvironment.getApplication()), nothingSaved())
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
        ui.onAllNodes(isRoot()).onFirst().performTouchInput { swipeLeft() }; ui.waitForIdle()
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
        assertEquals(listOf(0, 25, 50), phone.asked.filterIsInstance<Request.Browse>().filter { it.node == Node.Genres }.map { it.offset })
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

    private fun queuePhone() = object : Phone() {
        override suspend fun answer(request: Request) = if (request !is Request.Queue) super.answer(request) else
            Reply.QueueRows(listOf(Row("q0", "Queued first"), Row("q1", "Queued second")), 0, 0, 2)
    }
    private fun swipe(how: androidx.compose.ui.test.TouchInjectionScope.() -> Unit) { ui.onAllNodes(isRoot()).onFirst().performTouchInput(how); ui.waitForIdle() }
    private fun awaitPlayer() = ui.waitUntil(5_000) { Thread.sleep(20); ui.waitForIdle(); ui.onAllNodes(hasContentDescription("Pause")).fetchSemanticsNodes().isNotEmpty() }
    private fun at(text: String): Offset? = ui.onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()?.positionInRoot

    /** Where [text] is in each frame after [gesture], until the screen rests. */
    private fun frames(text: String, gesture: () -> Unit): List<Offset?> {
        ui.mainClock.autoAdvance = false
        gesture()
        val seen = (1..80).map { ui.mainClock.advanceTimeBy(16); Thread.sleep(2); at(text) }
        ui.mainClock.autoAdvance = true; ui.waitForIdle()
        return seen
    }

    @Test fun `each swipe brings its screen from the side it points away from`() {
        show(queuePhone())
        for ((text, up) in listOf("Queued first" to true, "Playback" to false)) {
            if (up) { swipe { swipeUp(startY = bottom * 0.8f, endY = bottom * 0.2f) }; await(text) } else { swipe { swipeDown(startY = bottom * 0.15f, endY = bottom * 0.8f) }; await(text) }
            back(); awaitPlayer()
            val ways = frames(text) {
                ui.onAllNodes(isRoot()).onFirst().performTouchInput { if (up) swipeUp(startY = bottom * 0.8f, endY = bottom * 0.2f) else swipeDown(startY = bottom * 0.15f, endY = bottom * 0.8f) }
            }.filterNotNull()
            println("$text comes from ${ways.first()} to ${ways.last()}")
            assertEquals("straight up or down", ways.first().x, ways.last().x, 1f)
            assertTrue("from the right side: $ways", if (up) ways.first().y > ways.last().y else ways.first().y < ways.last().y)
            back(); awaitPlayer()
        }
    }

    private fun picture(): IntArray {
        val view = (ui.onAllNodes(isRoot()).onLast().fetchSemanticsNode().root as ViewRootForTest).view
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        ui.runOnUiThread { view.draw(Canvas(image)) }
        return IntArray(image.width * image.height).also { image.getPixels(it, 0, image.width, 0, 0, image.width, image.height) }
    }

    @Test fun `a screen swiped away to the right does not come back to leave again`() {
        show(queuePhone())
        swipe { swipeUp(startY = bottom * 0.8f, endY = bottom * 0.2f) }; await("Queued first")
        val open = picture()
        /** The share of the screen that looks as the open queue does, leaving out what is plain black. */
        fun likeness(): Float { val now = picture(); val lit = open.indices.filter { open[it] != Color.BLACK }; return lit.count { open[it] == now[it] }.toFloat() / lit.size }
        ui.mainClock.autoAdvance = false
        ui.onAllNodes(isRoot()).onFirst().performTouchInput { swipeRight() }
        val seen = (1..60).map { ui.mainClock.advanceTimeBy(16); Thread.sleep(2); likeness() }
        ui.mainClock.autoAdvance = true; ui.waitForIdle()
        println("likeness: " + seen.map { (it * 100).toInt() })
        val gone = seen.indexOfFirst { it < 0.3f }
        assertTrue("it left: $seen", gone >= 0)
        assertTrue("it came back: ${seen.drop(gone)}", seen.drop(gone).none { it > 0.5f })
        awaitPlayer()
    }

    /** The share of the screen that is anything but black, frame by frame after [gesture]. */
    private fun lit(gesture: () -> Unit): List<Float> {
        ui.mainClock.autoAdvance = false
        gesture()
        val seen = (1..60).map { ui.mainClock.advanceTimeBy(16); Thread.sleep(2); picture().let { p -> p.count { it != Color.BLACK }.toFloat() / p.size } }
        ui.mainClock.autoAdvance = true; ui.waitForIdle()
        return seen
    }

    @Test fun `swiping back from a swiped screen never shows a black one`() {
        show(queuePhone())
        val ways = listOf<Triple<String, String, androidx.compose.ui.test.TouchInjectionScope.() -> Unit>>(
            Triple("queue", "Queued first") { swipeUp(startY = bottom * 0.8f, endY = bottom * 0.2f) },
            Triple("menu", "Playback") { swipeDown(startY = bottom * 0.15f, endY = bottom * 0.8f) },
            Triple("lyrics", "No lyrics found") { swipeRight() })
        for ((name, shows, open) in ways) {
            swipe(open)
            if (name != "lyrics") await(shows) else Thread.sleep(500)
            ui.waitForIdle()
            // Back the way it came for the lyrics, which are a page beside the player.
            val seen = lit { ui.onAllNodes(isRoot()).onFirst().performTouchInput { if (name == "lyrics") swipeLeft() else swipeRight() } }
            println("$name lit: " + seen.map { (it * 1000).toInt() })
            assertTrue("$name went black: ${seen.map { (it * 1000).toInt() }}", seen.none { it < 0.02f })
            awaitPlayer()
        }
    }

    @Test fun `a song picked in the queue shows the player, from the menu too`() {
        show(queuePhone())
        swipe { swipeDown(startY = bottom * 0.15f, endY = bottom * 0.8f) }; await("Playback")
        scrollTo("Queue"); ui.onAllNodes(hasText("Queue")).onFirst().performClick(); await("Queued second")
        ui.onAllNodes(hasText("Queued second")).onLast().performClick(); ui.waitForIdle()
        awaitPlayer()
    }

    @Test fun `a swipe to the library and back asks for no lyrics`() {
        val phone = queuePhone(); show(phone)
        swipe { swipeLeft() }; await("Library")
        swipe { swipeRight() }; awaitPlayer()
        Thread.sleep(300)
        assertEquals(emptyList<Request>(), phone.asked.filterIsInstance<Request.Lyrics>())
        swipe { swipeRight() }
        ui.waitUntil(5_000) { Thread.sleep(20); ui.waitForIdle(); phone.asked.any { it is Request.Lyrics } }
    }

    @Test fun `what was chosen for a swipe to the left is now on the right`() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).edit().putString("swipe-left", "Devices").commit()
        assertEquals(dev.rufinwear.wear.Swipe.Devices, Settings(app).swipeRight)
    }

    private fun awaitShown(text: String) = ui.waitUntil(5_000) { Thread.sleep(20); ui.waitForIdle(); ui.onAllNodes(hasContentDescription(text)).fetchSemanticsNodes().isNotEmpty() }
    private fun buttons() = listOf("Favorite", "Devices", "Lyrics", "Set volume", "Queue", "Shuffle", "Repeat", "More").filter { ui.onAllNodes(hasContentDescription(it)).fetchSemanticsNodes().isNotEmpty() }

    @Test fun `the player says where the song is, and another device's says only where it sounds`() {
        val phone = Phone()
        phone.state = phone.state.copy(playback = phone.state.playback.copy(status = Status.Paused, positionMs = 36_000))
        val model = show(phone)
        await("0:36 / 3:00")
        phone.state = State(2, phone.state.playback, peers = listOf(dev.rufinwear.protocol.Peer("desk", "Desk", true, true, "Theirs", "Them")))
        ui.waitUntil(5_000) { Thread.sleep(20); model.now.value.state!!.peers.isNotEmpty() }
        model.control("desk")
        await("On Desk")
        assertEquals(0, ui.onAllNodes(hasText("/", substring = true)).fetchSemanticsNodes().size)
    }

    @Test fun `shuffle has a button at first, lyrics and queue have none, and any button can be turned on or off`() {
        show(Phone())
        assertEquals(listOf("Devices", "Set volume", "Shuffle", "More"), buttons())
        java.io.File("build/screens").mkdirs()
        picture().let { java.io.File("build/screens/default-228.png").outputStream().use { out -> Bitmap.createBitmap(it, 456, 456, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, out) } }
        val settings = Settings(RuntimeEnvironment.getApplication())
        for (button in dev.rufinwear.wear.Button.entries) settings.show(button, false)
        assertTrue("the menu keeps its button while no swipe opens it", !settings.menuNeeded && !settings.shows(dev.rufinwear.wear.Button.Menu))
        settings.swipeDown = dev.rufinwear.wear.Swipe.Devices
        assertTrue(settings.shows(dev.rufinwear.wear.Button.Menu))
    }

    @Test fun `one switch for swiped buttons is carried over to a switch each`() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).edit().putBoolean("hide-icons", true).putString("swipe-up", "Devices").commit()
        val settings = Settings(app)
        assertEquals(listOf(dev.rufinwear.wear.Button.Volume, dev.rufinwear.wear.Button.Continue, dev.rufinwear.wear.Button.Shuffle), dev.rufinwear.wear.Button.entries.filter(settings::shows))
    }

    @Test fun `buttons chosen before there were more stay, and the new ones start as for everyone`() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).edit().putStringSet("hidden-buttons", setOf("Volume")).commit()
        val settings = Settings(app)
        fun hidden(settings: Settings) = dev.rufinwear.wear.Button.entries.filterNot(settings::shows).map { it.name }
        assertEquals(listOf("Volume", "Favorite", "Repeat"), hidden(settings))
        settings.show(dev.rufinwear.wear.Button.Favorite, true); settings.show(dev.rufinwear.wear.Button.Shuffle, false)
        assertEquals("after a restart", listOf("Volume", "Shuffle", "Repeat"), hidden(Settings(app)))
    }

    @Test fun `the volume bar takes a tap and a drag`() {
        val phone = Phone(); val model = show(phone)
        ui.onAllNodes(hasContentDescription("Set volume")).onFirst().performClick(); awaitShown("Volume bar")
        fun volume() = model.now.value.playback.volume!!
        java.io.File("build/screens").mkdirs()
        picture().let { java.io.File("build/screens/volume-bar-228.png").outputStream().use { out -> Bitmap.createBitmap(it, 456, 456, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, out) } }
        swipe { click(Offset(centerX, top + 14f)) }
        assertEquals("the top of the bar is half", 0.5f, volume(), 0.02f)
        // A point on the bar, by how far along it is from its left end.
        fun TouchInjectionScope.on(share: Double): Offset {
            val radius = width / 2f - 14f
            return Offset(centerX - radius * cos(PI * share).toFloat(), centerY - radius * sin(PI * share).toFloat())
        }
        swipe { down(on(0.5)); for (step in 1..10) moveTo(on(0.5 + step * 0.04)); up() }
        assertEquals(0.9f, volume(), 0.02f)
        swipe { click(Offset(centerX, bottom - 14f)) }
        assertEquals("the lower half isn't the bar", 0.9f, volume(), 0.02f)
        swipe { down(on(0.2)); moveTo(Offset(left + 40f, centerY + 80f)); up() }
        assertEquals("past the end stays there", 0f, volume(), 0.02f)
        ui.waitUntil(5_000) { Thread.sleep(20); phone.asked.any { ((it as? Request.Do)?.command as? Command.Volume)?.value == 0f } }
        assertEquals(1, ui.onAllNodes(hasContentDescription("Volume bar")).fetchSemanticsNodes().size)
    }

    @Test fun `a queue opened before shows at once, and follows changes while closed`() {
        val rows = java.util.concurrent.atomic.AtomicReference("Queued first")
        val slow = java.util.concurrent.atomic.AtomicBoolean(false)
        val phone = object : Phone() {
            override suspend fun answer(request: Request): Reply {
                if (request !is Request.Queue) return super.answer(request)
                if (slow.get()) delay(60_000)
                return Reply.QueueRows(listOf(Row("q0", rows.get())), 0, 0, 1)
            }
        }
        phone.state = phone.state.copy(playback = phone.state.playback.copy(queueRevision = 1, queueTotal = 1, queuePosition = 0))
        val model = show(phone)
        fun openQueue() = swipe { swipeUp(startY = bottom * 0.8f, endY = bottom * 0.2f) }
        openQueue(); await("Queued first"); back(); awaitPlayer()
        // Changed while it was closed: it is read without being opened.
        rows.set("Queued anew")
        phone.state = State(2, phone.state.playback.copy(queueRevision = 2))
        ui.waitUntil(10_000) { Thread.sleep(20); ui.waitForIdle(); model.queued?.rows?.rows?.first()?.title == "Queued anew" }
        slow.set(true)
        openQueue(); await("Queued anew")
    }

    @Test fun `one stroke opens one screen`() {
        show(queuePhone())
        swipe { down(Offset(centerX, bottom * 0.6f)); repeat(8) { moveBy(Offset(0f, -12f)) }; repeat(16) { moveBy(Offset(0f, 12f)) }; up() }
        await("Queued first")
        assertEquals(0, ui.onAllNodes(hasText("Playback")).fetchSemanticsNodes().size)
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

    @Test fun `news that says nothing new leaves the screen as it is`() {
        val phone = Phone(); val model = show(phone)
        val before = model.now.value
        val asked = phone.asked.size
        ui.waitUntil(5_000) { Thread.sleep(20); phone.asked.size > asked + 3 }
        assertTrue(before === model.now.value)
        phone.state = phone.state.copy(revision = 2, playback = phone.state.playback.copy(positionMs = 90_000))
        ui.waitUntil(5_000) { Thread.sleep(20); model.now.value.position(model.clock()) >= 90_000 }
    }

    @Test fun `a list opened again shows at once, and then what changed`() {
        val title = java.util.concurrent.atomic.AtomicReference("First")
        val gate = java.util.concurrent.atomic.AtomicReference(kotlinx.coroutines.CompletableDeferred(Unit))
        val phone = object : Phone() {
            override suspend fun answer(request: Request): Reply {
                if (request !is Request.Browse || request.node != Node.Genres) return super.answer(request)
                gate.get().await()
                return Reply.Page(listOf(Row("a", title.get())), false)
            }
        }
        show(phone); open("Genres"); await("First"); back()
        title.set("Changed"); gate.set(kotlinx.coroutines.CompletableDeferred())
        ui.onAllNodes(hasText("Genres")).onFirst().performClick(); ui.waitForIdle()
        await("First")
        gate.get().complete(Unit)
        await("Changed")
    }

    @Test fun `the next song of the same queue doesn't have it read again`() {
        val phone = object : Phone() {
            override suspend fun answer(request: Request) = if (request !is Request.Queue) super.answer(request) else
                Reply.QueueRows(List(100) { Row("q$it", "Queued $it") }, 0, state.playback.queuePosition, 100)
        }
        phone.state = phone.state.copy(playback = phone.state.playback.copy(queueRevision = 1, queueTotal = 100, queuePosition = 0))
        val model = show(phone)
        swipe { swipeUp(startY = bottom * 0.8f, endY = bottom * 0.2f) }; await("Queued 0"); back(); awaitPlayer()
        fun reads() = phone.asked.count { it is Request.Queue && it.limit > 3 }
        val before = reads()
        phone.state = State(2, phone.state.playback.copy(title = "Next", uri = "next", queuePosition = 1))
        await("Next"); Thread.sleep(500); ui.waitForIdle()
        assertEquals(before, reads())
        phone.state = State(3, phone.state.playback.copy(title = "Far", uri = "far", queuePosition = 90, queueRevision = 2))
        ui.waitUntil(5_000) { Thread.sleep(20); ui.waitForIdle(); reads() > before }
        assertTrue(model.queued != null)
    }
}
