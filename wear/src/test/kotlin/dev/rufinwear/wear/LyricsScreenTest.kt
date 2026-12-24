package dev.rufinwear.wear

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import dev.rufinwear.protocol.Command
import dev.rufinwear.protocol.LyricLine
import dev.rufinwear.protocol.LyricWord
import dev.rufinwear.protocol.LyricsState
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
import dev.rufinwear.wear.ui.RemoteApp
import dev.rufinwear.wear.ui.Sung
import dev.rufinwear.wear.ui.rows
import dev.rufinwear.wear.ui.sung
import dev.rufinwear.wear.ui.untilNext
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.swipeRight
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Lyrics, the places to play on, and pins, with a phone that is made up. Screens are saved to build/screens. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class LyricsScreenTest(private val size: Int) {
    companion object {
        @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name = "{0}dp") fun sizes() = listOf(arrayOf<Any>(192), arrayOf<Any>(228))

        /** A line every ten seconds, the second one with words of a second each. */
        val LINES = listOf("The harbour lights are going out", "One by one along the pier", "", "And I can hear the water breathing", "Slow tide, carry me", "Slow tide, carry me home", "Past the salt and copper", "Past the last of the snow")
            .mapIndexed { index, text -> LyricLine(text, 10_000L * index + 5_000, if (index != 1) emptyList() else text.split(" ").mapIndexed { word, it -> LyricWord("$it ", 15_000L + word * 1_000) }) }
    }

    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun close() = scope.cancel()

    private class Phone : PhoneLink {
        val asked = CopyOnWriteArrayList<Request>()
        @Volatile var state = State(1, Playback(Status.Paused, "Slow Tide", "Nadia Oyelaran", uri = "tide", positionMs = 17_000, durationMs = 90_000, canSeek = true, volume = 0.5f), outputs = true)
        @Volatile var lyrics: () -> Reply = { Reply.Lyrics(LyricsState.Found, LINES, "tide", "Lyrics from LRCLIB") }
        override suspend fun ask(request: Request): Reply {
            asked += request
            return when (request) {
                is Request.Watch -> { if (request.since == state.revision) delay(200); Reply.Current(state) }
                is Request.Lyrics -> lyrics()
                is Request.Browse -> Reply.Page(listOf(Row("a", "Harbour Lights", "Nadia Oyelaran", open = Node.Album(1), play = Playable.Page(Node.Album(1)))), false)
                Request.Outputs -> Reply.Outputs(listOf(Output("local", name = "Phone", selected = true), Output("remote", "d", "Desktop", "connect")))
                is Request.Art -> Reply.Image(ByteArray(0))
                else -> Reply.Done
            }
        }
        override suspend fun openOnPhone() = Unit
        fun now(change: State.() -> State) { state = state.change().copy(revision = state.revision + 1) }
        inline fun <reified T> last() = asked.last { it is T } as T
    }

    private fun show(phone: Phone): RemoteModel {
        RuntimeEnvironment.setQualifiers("w${size}dp-h${size}dp-small-notlong-round-watch-xhdpi")
        // These walks use the buttons that start off.
        val settings = Settings(RuntimeEnvironment.getApplication())
        for (button in listOf(Button.Lyrics, Button.Queue)) settings.show(button, true)
        val model = RemoteModel(phone, Settings(RuntimeEnvironment.getApplication()), Pins(RuntimeEnvironment.getApplication()), nothingSaved())
        scope.launch { model.follow(MutableStateFlow(false)) }
        ui.setContent { RemoteApp(model, false) }
        return model
    }
    private fun await(matcher: SemanticsMatcher) = try {
        ui.waitUntil(8_000) { Thread.sleep(20); ui.waitForIdle(); ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    } catch (failure: ComposeTimeoutException) {
        shot("failed")
        throw AssertionError("No ${matcher.description}, but " + ui.onAllNodes(hasText("", substring = true)).fetchSemanticsNodes().map { it.config.getOrNull(SemanticsProperties.Text) }, failure)
    }
    private fun await(text: String) = await(hasText(text, substring = true))
    private fun press(label: String) { await(hasContentDescription(label)); ui.onAllNodes(hasContentDescription(label)).onFirst().performClick(); ui.waitForIdle() }
    private fun tap(text: String) { await(text); ui.onAllNodes(hasText(text, substring = true)).onLast().performClick(); ui.waitForIdle() }
    private fun tapRow(text: String) { await(hasScrollAction()); ui.onAllNodes(hasScrollAction()).onLast().performScrollToNode(hasText(text)); tap(text) }
    private fun until(what: String, met: () -> Boolean) = try { ui.waitUntil(8_000) { Thread.sleep(20); ui.waitForIdle(); met() } } catch (failure: ComposeTimeoutException) { shot("failed"); throw AssertionError(what, failure) }
    /** The line that is lit, once it is [text]. */
    private fun awaitLit(text: String) = await(isSelected() and SemanticsMatcher("is \"$text\"") { node -> node.children.any { child -> child.config.getOrNull(SemanticsProperties.Text)?.any { text in it.text } == true } || node.config.getOrNull(SemanticsProperties.Text)?.any { text in it.text } == true })
    private fun shot(name: String) {
        repeat(8) { Thread.sleep(20); ui.mainClock.advanceTimeBy(100); ui.waitForIdle() }
        val view = (ui.onAllNodes(isRoot()).onLast().fetchSemanticsNode().root as ViewRootForTest).view
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        ui.runOnUiThread { view.draw(Canvas(image)) }
        val round = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        Canvas(round).drawCircle(image.width / 2f, image.height / 2f, image.width / 2f, Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = BitmapShader(image, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) })
        File("build/screens").apply { mkdirs() }.resolve("$name-$size.png").outputStream().use { round.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun `the lines are lit when they are sung`() {
        assertEquals(Sung(-1, 0), LINES.sung(0)); assertEquals(Sung(0, 0), LINES.sung(5_000)); assertEquals(Sung(1, 3), LINES.sung(17_500))
        assertEquals(5_000L, LINES.untilNext(0)); assertEquals(500L, LINES.untilNext(17_500)); assertEquals(null, LINES.untilNext(99_000))
        assertEquals(LINES, LINES.rows())
        // A pause too short to be one.
        assertEquals(listOf("a", "b"), listOf(LyricLine("a", 0), LyricLine("", 1_000), LyricLine("b", 2_000)).rows().map { it.text })
    }

    @Test fun `lyrics follow the song, and a tap on a line goes there`() {
        val phone = Phone(); show(phone)
        await(hasContentDescription("Lyrics")); shot("player-ways")
        press("Lyrics"); awaitLit("One by one along the pier"); shot("lyrics-words")
        phone.now { copy(playback = playback.copy(positionMs = 36_000)) }
        awaitLit("And I can hear the water breathing"); shot("lyrics")
        tap("Slow tide, carry me home"); awaitLit("Slow tide, carry me home")
        assertEquals(Request.Do(Command.SeekTo(55_000)), phone.last<Request.Do>())
    }

    @Test fun `only lyrics that are shown keep the screen on`() {
        val phone = Phone(); phone.state = phone.state.copy(playback = phone.state.playback.copy(status = Status.Playing, durationMs = 900_000))
        show(phone); await("Slow Tide")
        fun on() = (ui.onAllNodes(isRoot()).onFirst().fetchSemanticsNode().root as ViewRootForTest).view.keepScreenOn
        fun touch(how: TouchInjectionScope.() -> Unit) { ui.onAllNodes(isRoot()).onFirst().performTouchInput(how); ui.waitForIdle() }
        repeat(3) { Thread.sleep(300); ui.waitForIdle() }
        assertFalse("the player", on())
        // The lyrics peek in beside the player while a finger rests on it.
        touch { down(center); repeat(10) { moveBy(Offset(width * 0.03f, 0f)) } }
        await("One by one"); assertFalse("they only peek in", on())
        touch { up() }
        touch { swipeRight(startX = width * 0.2f, endX = width * 0.95f) }
        until("the lyrics") { on() }
        touch { swipeLeft(startX = width * 0.9f, endX = width * 0.1f) }
        until("the player again") { !on() }
        press("Lyrics"); until("as a screen of their own") { on() }
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        until("back from there") { !on() }
    }

    @Test fun `another song brings its own lyrics, also when Rufin is still at the old one`() {
        val phone = Phone(); show(phone); press("Lyrics"); await("One by one")
        phone.now { copy(playback = playback.copy(title = "Hallway", uri = "hall")) }
        until("asked again") { phone.asked.count { it is Request.Lyrics } >= 3 }
        phone.lyrics = { Reply.Lyrics(LyricsState.Found, listOf(LyricLine("Plain words"), LyricLine("without a time")), "hall") }
        await("Plain words"); shot("lyrics-plain")
        phone.lyrics = { Reply.Lyrics(LyricsState.None, uri = "attic") }
        phone.now { copy(playback = playback.copy(title = "Attic", uri = "attic")) }
        await("No lyrics found"); shot("lyrics-none")
    }

    @Test fun `on another device the lines follow from the one that was tapped`() {
        val phone = Phone()
        phone.state = phone.state.copy(peers = listOf(Peer("d", "Desktop", true, true, "Slow Tide", "Nadia Oyelaran", uri = "tide")))
        val model = show(phone); await("Slow Tide"); ui.runOnUiThread { model.control("d") }
        press("Lyrics"); await("Tap the line you hear"); shot("lyrics-desktop")
        assertEquals(Request.Lyrics("d"), phone.last<Request.Lyrics>())
        tap("The harbour lights"); awaitLit("The harbour lights")
        assertEquals(Request.Do(Command.SeekTo(5_000), "d"), phone.last<Request.Do>())
        val place = model.now.value.lyricsPosition(model.clock())!!
        assertTrue("$place", place in 5_000..9_000)
        phone.now { copy(peers = peers.map { it.copy(playing = false) }) }
        until("it stands while it is paused") { model.now.value.place?.runs == false }
        phone.now { copy(peers = peers.map { it.copy(title = "Hallway", uri = "hall") }) }
        until("it is gone with the song") { model.now.value.place == null }
    }

    @Test fun `plays on a chosen device only when asked to`() {
        val phone = Phone(); show(phone); await("Slow Tide")
        fun albums() { ui.onAllNodes(isRoot()).onFirst().performTouchInput { swipeLeft() }; ui.waitForIdle(); tapRow("Albums"); await("Harbour Lights") }
        fun hold() { ui.onAllNodes(hasText("Harbour Lights")).onLast().performTouchInput { longClick() }; ui.waitForIdle() }
        albums(); hold(); await("Play next"); tapRow("Play on…"); await("Desktop"); shot("play-on"); tap("Desktop")
        until("it plays there") { phone.asked.any { it is Request.PlayOn } }
        assertEquals(Request.PlayOn(Playable.Page(Node.Album(1)), Output("remote", "d", "Desktop", "connect")), phone.last<Request.PlayOn>())
        assertFalse(phone.asked.any { it is Request.SetOutput || it is Request.Play })
        await(hasContentDescription("Devices"))
        phone.now { copy(outputs = false) }; ui.waitForIdle()
        albums(); hold(); await("Play next"); ui.onAllNodes(hasText("Play on…")).fetchSemanticsNodes().let { assertTrue(it.isEmpty()) }
    }

    @Test fun `an album is pinned and taken off again`() {
        val phone = Phone(); val model = show(phone); await("Slow Tide")
        ui.onAllNodes(isRoot()).onFirst().performTouchInput { swipeLeft() }; ui.waitForIdle(); tapRow("Albums"); await("Harbour Lights")
        for ((label, count) in listOf("Pin to tile" to 1, "Remove from tile" to 0)) {
            ui.onAllNodes(hasText("Harbour Lights")).onLast().performTouchInput { longClick() }; ui.waitForIdle()
            await("Play next"); tapRow(label); until(label) { model.pins.rows.size == count }
            assertEquals(count, Pins(RuntimeEnvironment.getApplication()).rows.size)
        }
    }
}
