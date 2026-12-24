package dev.rufinwear.wear

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Shader
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.ExperimentalTestApi
import dev.rufinwear.protocol.Command
import dev.rufinwear.protocol.Mode
import dev.rufinwear.protocol.Node
import dev.rufinwear.protocol.Playback
import dev.rufinwear.protocol.Problem
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.Status
import dev.rufinwear.protocol.Wire
import dev.rufinwear.relay.Host
import dev.rufinwear.relay.PhoneVolume
import dev.rufinwear.relay.Relay
import dev.rufinwear.relay.RufinClient
import dev.rufinwear.relay.SignIn
import dev.rufinwear.relay.SignInStore
import dev.rufinwear.wear.ui.RemoteApp
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Uses the watch app as a person does, on a small and a large watch, against the running Rufins LiveRelayTest
 * describes; only the Bluetooth between the two apps is left out. Each screen is saved to build/screens.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class LiveAppTest(private val size: Int) {
    companion object {
        @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name = "{0}dp") fun sizes() = listOf(arrayOf<Any>(192), arrayOf<Any>(228))
    }

    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private class Store(override val address: String, override var signIn: SignIn?) : SignInStore
    private object Headless : Host {
        override val volume: PhoneVolume? = null
        override val rufinInstalled = true
        override fun wake() = Unit
        override fun release() = Unit
        override fun shrink(image: ByteArray, size: Int): ByteArray? = null
    }
    private class DirectLink(val relay: Relay) : PhoneLink {
        override suspend fun ask(request: Request) = Wire.reply(Wire.encode(relay.handle(Wire.request(Wire.encode(request)))))
        override suspend fun openOnPhone() = Unit
    }

    private fun rufin(prefix: String): Relay {
        val url = System.getenv("${prefix}_URL").orEmpty()
        assumeTrue("${prefix}_URL is not set", url.isNotEmpty())
        return Relay(RufinClient(Store(url, SignIn.Token(System.getenv("${prefix}_TOKEN").orEmpty()))), Headless, scope)
    }

    private fun show(link: PhoneLink, ambient: Boolean = false): RemoteModel {
        RuntimeEnvironment.setQualifiers("w${size}dp-h${size}dp-small-notlong-round-watch-xhdpi")
        // These walks use the buttons that start off.
        val settings = Settings(RuntimeEnvironment.getApplication())
        for (button in listOf(Button.Lyrics, Button.Queue)) settings.show(button, true)
        val model = RemoteModel(link, Settings(RuntimeEnvironment.getApplication()), Pins(RuntimeEnvironment.getApplication()), nothingSaved())
        scope.launch { model.follow(MutableStateFlow(ambient)) }
        ui.setContent { RemoteApp(model, ambient) }
        return model
    }

    @After fun close() = scope.cancel()

    private fun Relay.now() = runBlocking { (handle(Request.Watch()) as Reply.Current).state.playback }
    private fun Relay.start(album: String) = runBlocking {
        handle(Request.Do(Command.Shuffle(false)))
        // It would lengthen every short queue.
        handle(Request.Do(Command.AutoDj(false)))
        val row = (handle(Request.Browse(Node.Albums)) as Reply.Page).rows.first { it.title == album }
        assertEquals(Reply.Done, handle(Request.Play(row.play!!)))
    }
    private fun Relay.until(what: String, expected: (Playback) -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!expected(now())) { if (System.nanoTime() > end) throw AssertionError("$what: ${now()}"); ui.waitForIdle(); Thread.sleep(50) }
    }

    private fun await(matcher: SemanticsMatcher) = try {
        ui.waitUntil(10_000) { Thread.sleep(20); ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    } catch (failure: ComposeTimeoutException) {
        shot("failed"); throw AssertionError("Never showed ${matcher.description}; see failed-$size.png", failure)
    }
    private fun await(text: String) = await(hasText(text, substring = true))
    private fun tap(text: String) { await(text); ui.onAllNodes(hasText(text, substring = true)).onFirst().performClick(); ui.waitForIdle() }
    private fun press(label: String) { await(hasContentDescription(label)); ui.onAllNodes(hasContentDescription(label)).onFirst().performClick(); ui.waitForIdle() }
    private fun hold(label: String) { await(hasContentDescription(label)); ui.onAllNodes(hasContentDescription(label)).onFirst().performTouchInput { longClick() }; ui.waitForIdle() }
    private fun toLibrary() {
        ui.onAllNodes(isRoot()).onFirst().performTouchInput { swipeLeft() }; ui.waitForIdle()
        // It stays where it was scrolled to.
        val shown = listOf("Library", "Playlists").any { text -> runCatching { ui.onNodeWithText(text).assertIsDisplayed() }.isSuccess }
        if (!shown) { shot("failed"); throw AssertionError("The library isn't there; see failed-$size.png") }
    }

    /** Brings a row to the middle, as a turn of the crown does, before it is tapped. */
    private fun tapRow(text: String) { await(hasScrollAction()); scrollTo(text); tap(text) }
    private fun scrollTo(text: String) { ui.onAllNodes(hasScrollAction()).onLast().performScrollToNode(hasText(text, substring = true)); ui.waitForIdle() }

    private fun picture(root: SemanticsMatcher = isRoot()): Bitmap {
        // A dialog has a window of its own, which captureToImage takes for the one behind it.
        val view = (ui.onAllNodes(root).onLast().fetchSemanticsNode().root as ViewRootForTest).view
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        ui.runOnUiThread { view.draw(Canvas(image)) }
        return image
    }

    /** The colors of the play button and of the cover behind the player. */
    private fun colors(): Pair<Int, Int> {
        repeat(30) { Thread.sleep(40); ui.mainClock.advanceTimeBy(100); ui.waitForIdle() }
        val play = ui.onAllNodes(hasContentDescription("Pause")).onFirst().fetchSemanticsNode().boundsInRoot
        val image = picture()
        return image.getPixel((play.left + play.width * 0.2f).toInt(), play.center.y.toInt()) to image.getPixel(image.width / 2, (play.bottom + image.height * 0.06f).toInt())
    }

    /** The screen as the round glass shows it. */
    private fun shot(name: String, showing: String? = null) {
        // Covers come after the rows they belong to.
        repeat(8) { Thread.sleep(40); ui.mainClock.advanceTimeBy(100); ui.waitForIdle() }
        val root = if (showing == null) isRoot() else isRoot() and hasAnyDescendant(hasText(showing))
        val image = picture(root)
        val round = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        Canvas(round).drawCircle(image.width / 2f, image.height / 2f, image.width / 2f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = BitmapShader(image, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) })
        File("build/screens").apply { mkdirs() }.resolve("$name-$size.png").outputStream().use { round.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun `controls the phone`() {
        val phone = rufin("RUFIN_LIVE"); phone.start("Rooms Without Doors"); phone.until("plays") { it.title == "Hallway" }
        show(DirectLink(phone))
        await("Hallway"); shot("player")
        press("Pause"); phone.until("paused") { it.status == Status.Paused }
        press("Play"); phone.until("playing") { it.status == Status.Playing }
        press("Next"); phone.until("next") { it.title.startsWith("A Very Long") }
        await("A Very Long"); shot("player-long")
        val before = phone.now().volume!!
        val down = before > 0.5f
        ui.onAllNodes(isRoot()).onFirst().performRotaryScrollInput { rotateToScrollVertically(if (down) -200f else 200f) }
        ui.mainClock.advanceTimeBy(300); shot("volume")
        phone.until("the crown turned the volume") { if (down) it.volume!! < before else it.volume!! > before }
        val from = phone.now().positionMs
        hold("Next"); phone.until("a long press skips on") { it.title.startsWith("A Very Long") && it.positionMs - from in 18_000..28_000 }
        press("Queue"); await("Queue · 3"); shot("queue")
        tapRow("Attic"); phone.until("jumped") { it.title == "Attic" }
        press("More"); await("Playback"); shot("more")
        val shuffled = phone.now().shuffle
        press("Shuffle"); phone.until("shuffle") { it.shuffle != shuffled }
        press("Shuffle"); phone.until("shuffle back") { it.shuffle == shuffled }
        scrollTo("Sleep timer"); shot("more-end"); tap("Sleep timer"); phone.until("sleep timer") { it.sleeping }
        tap("Sleep timer"); phone.until("no sleep timer") { !it.sleeping }
    }

    @Test fun `browses the library and plays from it`() {
        val phone = rufin("RUFIN_LIVE"); phone.start("Harbour Lights"); phone.until("plays") { it.title == "Slow Tide" }
        show(DirectLink(phone))
        await("Slow Tide")
        toLibrary(); shot("library")
        tapRow("Playlists"); await("Evening walk"); shot("playlists")
        tap("Evening walk"); await("Salt & Copper"); shot("playlist")
        tapRow("Salt & Copper"); phone.until("the playlist plays from there") { it.title == "Salt & Copper" && it.queueTotal == 2 }
        // Playing leads back to the player.
        await(hasContentDescription("Pause"))
        toLibrary(); tapRow("Albums"); await("Zimní zahrada"); shot("albums")
        scrollTo("Zimní zahrada"); ui.onAllNodes(hasText("Zimní zahrada")).onFirst().performTouchInput { longClick() }
        await("Play next"); shot("options", "Play next"); tapRow("Add to queue"); phone.until("queued") { it.queueTotal == 5 && it.title == "Salt & Copper" }
        ui.waitForIdle(); shot("notice")
        tapRow("Zimní zahrada"); await("Sníh"); shot("album")
        press("Shuffle"); phone.until("the album plays shuffled") { it.shuffle && it.queueTotal == 3 && it.album == "Zimní zahrada" }
    }

    @Test fun `a swipe reaches the library, also when the song and its colors change under the finger`() {
        val phone = rufin("RUFIN_LIVE"); phone.start("Harbour Lights"); phone.until("plays") { it.title == "Slow Tide" }
        show(DirectLink(phone)); await("Slow Tide")
        toLibrary()
        val screen = ui.onAllNodes(isRoot()).onFirst()
        for ((album, title) in listOf("Rooms Without Doors" to "Hallway", "Harbour Lights" to "Slow Tide")) {
            screen.performTouchInput { swipeRight() }; ui.waitForIdle()
            screen.performTouchInput { down(centerRight) }
            for (step in 1..12) {
                if (step == 6) { phone.start(album); await(title); Thread.sleep(300); ui.waitForIdle() }
                screen.performTouchInput { moveTo(Offset(right * (1 - step / 12f), centerY)) }
            }
            screen.performTouchInput { up() }; ui.waitForIdle()
            ui.onNodeWithText("Library").assertIsDisplayed()
        }
    }

    @Test fun `changes the queue and saves a song`() {
        val phone = rufin("RUFIN_LIVE"); phone.start("Harbour Lights"); phone.until("plays") { it.title == "Slow Tide" && it.queueTotal == 4 }
        fun queue() = runBlocking { (phone.handle(Request.Queue()) as Reply.QueueRows).rows.map { it.title } }
        val model = show(DirectLink(phone)); await("Slow Tide")
        fun row(text: String) = ui.onAllNodes(hasText(text)).onLast()
        ui.onAllNodes(isRoot()).onFirst().performTouchInput { swipeUp(startY = bottom * 0.85f, endY = bottom * 0.2f) }; ui.waitForIdle(); await("Queue ·")
        scrollTo("Night Ferry"); row("Night Ferry").performTouchInput { swipeLeft(startX = right * 0.8f, endX = right * 0.4f, durationMillis = 700) }; ui.waitForIdle()
        press("Move up"); press("Move up"); shot("live-queue-moved")
        phone.until("moved") { queue() == listOf("Slow Tide", "Night Ferry", "Lantern Row", "Salt & Copper") }
        ui.waitUntil(10_000) { Thread.sleep(20); ui.waitForIdle(); model.queued?.edited == false }
        scrollTo("Salt & Copper"); row("Salt & Copper").performTouchInput { swipeLeft(startX = right * 0.95f, endX = right * 0.05f) }; await("Undo"); shot("live-queue-undo")
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        phone.until("taken out") { it.queueTotal == 3 && queue() == listOf("Slow Tide", "Night Ferry", "Lantern Row") }
        assertEquals("Slow Tide", phone.now().title)
        press("More"); tapRow("Add to playlist"); await("Evening walk"); shot("live-add-to"); tap("Evening walk"); await("Already in Evening walk"); shot("live-added")
        toLibrary(); await("Recently played"); shot("live-recent")
    }

    @Test fun `home and search`() {
        val phone = rufin("RUFIN_LIVE"); show(DirectLink(phone))
        await(hasContentDescription("More"))
        toLibrary(); tapRow("Home"); await("Mixes"); shot("home")
    }

    @Test fun `controls another device and brings its queue to the phone`() {
        val phone = rufin("RUFIN_LIVE"); val desktop = rufin("RUFIN_LIVE_PEER")
        phone.start("Harbour Lights"); desktop.start("Rooms Without Doors"); desktop.until("plays") { it.title == "Hallway" }
        show(DirectLink(phone))
        await(hasContentDescription("Devices")); press("Devices"); await("Desktop"); await("Hallway"); shot("devices")
        tapRow("Desktop"); await("On Desktop"); shot("player-desktop")
        press("Pause"); desktop.until("the desktop paused") { it.status == Status.Paused }
        press("Play"); desktop.until("the desktop plays") { it.status == Status.Playing }
        press("Next"); desktop.until("the desktop's next") { it.title.startsWith("A Very Long") }
        assertEquals("Harbour Lights", phone.now().album)
        runBlocking { phone.handle(Request.Do(Command.PlayPause)) }; phone.until("the phone is quiet") { it.status == Status.Paused }
        val from = desktop.now().positionMs
        hold("Next"); await("+20 seconds"); shot("skip")
        desktop.until("the desktop skipped on") { it.status == Status.Playing && it.positionMs - from in 18_000..32_000 }
        assertTrue(desktop.now().title.startsWith("A Very Long"))
        val offered = (runBlocking { phone.handle(Request.Watch()) } as Reply.Current).state.outputs
        if (offered) {
            press("More"); await("Take over"); shot("more-desktop"); tapRow("Take over")
            phone.until("the phone took over") { it.castingTo == "Desktop" && it.title.startsWith("A Very Long") && it.status == Status.Playing }
            assertEquals(Status.Playing, desktop.now().status)
            await("· Desktop"); await(hasContentDescription("Queue")); shot("player-taken")
            val here = (runBlocking { phone.handle(Request.Outputs) } as Reply.Outputs).outputs.first { it.kind == "local" }
            runBlocking { phone.handle(Request.SetOutput(here)) }; phone.until("back on the phone") { it.castingTo == null }
            if (phone.now().status == Status.Playing) runBlocking { phone.handle(Request.Do(Command.PlayPause)) }
            runBlocking { desktop.handle(Request.Do(Command.PlayPause)) }; desktop.until("the desktop plays its own") { it.status == Status.Playing }
            press("Devices"); await("Control"); tapRow("Desktop"); await("On Desktop")
        }
        press("More"); await("Continue on phone"); if (!offered) shot("more-desktop")
        tapRow("Continue on phone"); phone.until("continued here") { it.title.startsWith("A Very Long") }
        desktop.until("it paused there") { it.status == Status.Paused }
    }

    @Test fun `the cover and the colors follow the song`() {
        val phone = rufin("RUFIN_LIVE"); phone.start("Harbour Lights")
        runBlocking {
            val row = (phone.handle(Request.Browse(Node.Albums)) as Reply.Page).rows.first { it.title == "Rooms Without Doors" }
            phone.handle(Request.Play(row.play!!, Mode.Next))
        }
        phone.until("queued") { it.title == "Slow Tide" && it.queueTotal > 3 }
        show(DirectLink(phone)); await("Slow Tide")
        val before = colors()
        press("Next"); await("Hallway")
        val after = colors()
        assertNotEquals("the button", before.first, after.first)
        assertNotEquals("the cover", before.second, after.second)
    }

    @Test fun `a slow cover leaves the background blank, and the next one is there in advance`() {
        val phone = rufin("RUFIN_LIVE"); phone.start("Harbour Lights")
        val rows = runBlocking { (phone.handle(Request.Browse(Node.Albums)) as Reply.Page).rows }
        fun next(album: String) = runBlocking { phone.handle(Request.Play(rows.first { it.title == album }.play!!, Mode.Next)) }
        next("Rooms Without Doors"); phone.until("queued") { it.title == "Slow Tide" && it.queueTotal > 3 }
        val open = MutableStateFlow(true)
        show(object : PhoneLink by DirectLink(phone) {
            val direct = DirectLink(phone)
            override suspend fun ask(request: Request): Reply { if (request is Request.Art) open.first { it }; return direct.ask(request) }
        })
        await("Slow Tide"); val first = colors()
        assertNotEquals("the first cover", Color.BLACK, first.second)
        // By now the next cover came, so a stuck connection does not matter to it.
        ui.mainClock.advanceTimeBy(2_000); repeat(20) { Thread.sleep(50); ui.waitForIdle() }
        open.value = false
        press("Next"); await("Hallway"); val second = colors()
        assertNotEquals("the next cover is there", Color.BLACK, second.second)
        assertNotEquals("it is another one", first.second, second.second)
        phone.start("Zimní zahrada"); await("Sníh")
        assertEquals("blank until its cover comes", Color.BLACK, colors().second)
        open.value = true
        assertNotEquals("its cover", Color.BLACK, colors().second)
    }

    @Test fun `lyrics follow what the phone plays`() {
        val phone = rufin("RUFIN_LIVE"); phone.start("Harbour Lights"); phone.until("plays") { it.title == "Slow Tide" }
        show(DirectLink(phone)); press("Lyrics"); await("Line 1 of the slow tide"); await("Line 2 of the slow tide")
        scrollTo("Line 4 of the slow tide"); ui.onAllNodes(hasText("Line 4 of the slow tide")).onFirst().performClick()
        phone.until("it went to that line") { it.positionMs in 19_500..25_000 }
        shot("lyrics-live")
        val line = ui.onAllNodes(hasText("Line 4 of the slow tide")).onFirst().fetchSemanticsNode().boundsInRoot
        val middle = ui.onAllNodes(isRoot()).onFirst().fetchSemanticsNode().size.height / 2f
        assertTrue("${line.center.y} is not in the middle, $middle", Math.abs(line.center.y - middle) < 80)
    }

    @Test fun `seeks on the ring`() {
        val phone = rufin("RUFIN_LIVE"); phone.start("Harbour Lights"); phone.until("plays") { it.title == "Slow Tide" }
        show(DirectLink(phone)); await(hasContentDescription("Pause"))
        val length = phone.now().durationMs
        val button = ui.onAllNodes(hasContentDescription("Pause")).onFirst().fetchSemanticsNode().boundsInRoot
        val ring = button.width / 2 + (if (size >= 225) 8 else 8) * 2f
        fun at(turn: Double) = button.center + Offset((ring * Math.sin(turn * 2 * Math.PI)).toFloat(), (-ring * Math.cos(turn * 2 * Math.PI)).toFloat())
        val screen = ui.onAllNodes(isRoot()).onFirst()
        screen.performTouchInput { down(at(0.5)); up() }
        phone.until("a tap at the bottom is the middle of the song") { it.positionMs in (length * 0.45).toLong()..(length * 0.55).toLong() + 4_000 }
        screen.performTouchInput { down(at(0.5)); for (step in 1..10) moveTo(at(0.5 - step * 0.03)) }; ui.waitForIdle(); await(hasContentDescription("Seeking")); shot("seek")
        screen.performTouchInput { up() }
        phone.until("a drag along the ring goes back") { it.positionMs in (length * 0.15).toLong()..(length * 0.25).toLong() + 4_000 }
        assertEquals(Status.Playing, phone.now().status)
        // Past the top it stops at the start.
        screen.performTouchInput { down(at(0.1)); for (step in 1..10) moveTo(at(0.1 - step * 0.03)); up() }
        phone.until("back to the start") { it.positionMs < 6_000 }
        screen.performTouchInput { down(button.center) }; ui.mainClock.advanceTimeBy(300); shot("pressed"); screen.performTouchInput { up() }
        phone.until("the button still pauses") { it.status == Status.Paused }
    }

    @Test fun `swipes open what the settings say, and holding skip goes as far as they say`() {
        val phone = rufin("RUFIN_LIVE"); phone.start("Harbour Lights"); phone.until("plays") { it.title == "Slow Tide" }
        show(DirectLink(phone)); await(hasContentDescription("Pause"))
        fun swipe(gesture: TouchInjectionScope.() -> Unit) { ui.onAllNodes(isRoot()).onFirst().performTouchInput(gesture); ui.waitForIdle() }
        fun up() = swipe { swipeUp(startY = bottom * 0.85f, endY = bottom * 0.2f) }
        fun down() = swipe { swipeDown(startY = bottom * 0.15f, endY = bottom * 0.8f) }
        fun back() { ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }; ui.waitForIdle() }
        shot("player-new")
        up(); await("Queue ·"); shot("sheet-queue"); down(); await(hasContentDescription("Pause"))
        down(); await("Playback"); shot("sheet-menu")
        // A drag that starts where the menu ends puts it away, and so does the way back.
        ui.onAllNodes(hasScrollToIndexAction()).onLast().performScrollToNode(hasText("Settings")); ui.waitForIdle()
        // The first finishes the scroll.
        up(); up(); await(hasContentDescription("Pause"))
        down(); await("Playback"); back(); await(hasContentDescription("Pause"))
        swipe { swipeRight() }; await("Line 1 of the slow tide"); shot("page-lyrics")
        swipe { swipeLeft() }; await(hasContentDescription("Pause"))
        swipe { swipeLeft() }; await("Library"); scrollTo("Settings"); shot("library-end"); tap("Settings"); await("Swipes on the player"); shot("settings")
        // Each tap moves on to the next choice: queue, lyrics, menu, devices.
        tapRow("Swipe up"); tapRow("Volume"); shot("settings-hidden"); scrollTo("20 s"); ui.onAllNodes(isRoot()).onFirst().performTouchInput { swipeUp() }; ui.waitForIdle(); press("Longer"); await("30 s"); shot("settings-end")
        back(); await("Radio"); swipe { swipeRight() }; await(hasContentDescription("Pause")); shot("player-hidden")
        ui.onAllNodes(hasContentDescription("Set volume")).assertCountEquals(0); ui.onAllNodes(hasContentDescription("More")).assertCountEquals(1)
        ui.onAllNodes(hasContentDescription("Queue")).assertCountEquals(1)
        val from = phone.now().positionMs
        hold("Next"); phone.until("30 seconds on") { it.title == "Slow Tide" && it.positionMs - from in 28_000..38_000 }
        fun menu(node: SemanticsMatcher) {
            down(); await("Playback")
            ui.onAllNodes(hasScrollToIndexAction()).onLast().performScrollToNode(node); ui.waitForIdle()
        }
        menu(hasText("Sleep timer")); shot("menu-scrolled"); back(); await(hasContentDescription("Pause"))
        menu(hasContentDescription("Back 30 seconds"))
        val there = phone.now().positionMs
        press("Back 30 seconds"); phone.until("30 seconds back") { it.positionMs < there - 20_000 }
    }

    @Test fun `always on`() {
        val phone = rufin("RUFIN_LIVE"); phone.start("Harbour Lights"); phone.until("plays") { it.title == "Slow Tide" }
        show(DirectLink(phone), ambient = true); await("Slow Tide"); shot("ambient")
    }

    @Test fun `says what is wrong`() {
        show(object : PhoneLink {
            override suspend fun ask(request: Request) = Reply.Failed(Problem.NotApproved)
            override suspend fun openOnPhone() = Unit
        })
        await("Approve on phone"); shot("approve")
    }
}
