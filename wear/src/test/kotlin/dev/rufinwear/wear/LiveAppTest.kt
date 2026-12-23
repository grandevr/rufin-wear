package dev.rufinwear.wear

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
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
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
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
import androidx.compose.ui.test.ExperimentalTestApi
import dev.rufinwear.protocol.Command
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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

    @get:Rule val ui = createComposeRule()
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
        val model = RemoteModel(link)
        scope.launch { model.follow { ambient } }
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
        try { ui.onNodeWithText("Library").assertIsDisplayed() } catch (failure: AssertionError) { shot("failed"); throw failure }
    }

    /** Brings a row to the middle, as a turn of the crown does, before it is tapped. */
    private fun tapRow(text: String) { await(hasScrollAction()); scrollTo(text); tap(text) }
    private fun scrollTo(text: String) { ui.onAllNodes(hasScrollAction()).onLast().performScrollToNode(hasText(text, substring = true)); ui.waitForIdle() }

    /** The screen as the round glass shows it. */
    private fun shot(name: String, showing: String? = null) {
        // Covers come after the rows they belong to.
        repeat(8) { Thread.sleep(40); ui.mainClock.advanceTimeBy(100); ui.waitForIdle() }
        val root = if (showing == null) isRoot() else isRoot() and hasAnyDescendant(hasText(showing))
        // A dialog has a window of its own, which captureToImage takes for the one behind it.
        val view = (ui.onAllNodes(root).onLast().fetchSemanticsNode().root as ViewRootForTest).view
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        ui.runOnUiThread { view.draw(Canvas(image)) }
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
            await("On Desktop"); await(hasContentDescription("Queue")); shot("player-taken")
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
