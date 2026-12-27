package dev.rufinwear.wear

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import dev.rufinwear.protocol.Command
import dev.rufinwear.protocol.Peer
import dev.rufinwear.protocol.Playback
import dev.rufinwear.protocol.Repeat
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.State
import dev.rufinwear.protocol.Status
import dev.rufinwear.wear.ui.RemoteApp
import java.io.File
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The player with few and with all of its buttons, on small and large round screens. Screens are saved to build/screens. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class PlayerButtonsTest(private val size: Int) {
    companion object {
        @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name = "{0}dp") fun sizes() = listOf(arrayOf<Any>(192), arrayOf<Any>(212), arrayOf<Any>(228), arrayOf<Any>(240))
        private val LABELS = mapOf(Button.Favorite to "Favorite", Button.Devices to "Devices", Button.Lyrics to "Lyrics", Button.Volume to "Set volume",
            Button.Queue to "Queue", Button.Shuffle to "Shuffle", Button.Repeat to "Repeat", Button.Menu to "More")
    }

    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun close() = scope.cancel()

    private class Phone : PhoneLink {
        val done = CopyOnWriteArrayList<Command>()
        @Volatile var state = State(1, Playback(Status.Paused, "Slow Tide", "The Paper Kites Club", uri = "tide", positionMs = 754_000, durationMs = 2_712_000, canSeek = true, volume = 0.5f),
            peers = listOf(Peer("d", "Desktop", reachable = true, title = "Elsewhere")))
        override suspend fun ask(request: Request): Reply {
            if (request is Request.Do) {
                val playback = state.playback
                state = state.copy(revision = state.revision + 1, playback = when (val command = request.command) {
                    is Command.Favorite -> playback.copy(favorite = command.on)
                    is Command.Shuffle -> playback.copy(shuffle = command.on)
                    is Command.SetRepeat -> playback.copy(repeat = command.mode)
                    else -> playback
                })
                done += request.command
            }
            if (request is Request.Watch) { if (request.since == state.revision) delay(200); return Reply.Current(state) }
            return Reply.Done
        }
        override suspend fun openOnPhone() = Unit
    }

    private fun show(phone: Phone, buttons: Collection<Button>): RemoteModel {
        RuntimeEnvironment.setQualifiers("w${size}dp-h${size}dp-small-notlong-round-watch-xhdpi")
        val settings = Settings(RuntimeEnvironment.getApplication())
        for (button in Button.entries) settings.show(button, button in buttons)
        val model = RemoteModel(phone, settings, Pins(RuntimeEnvironment.getApplication()), nothingSaved())
        scope.launch { model.follow(MutableStateFlow(false)) }
        ui.setContent { RemoteApp(model, false) }
        await { ui.onAllNodes(hasText("Slow Tide")).fetchSemanticsNodes().isNotEmpty() }
        return model
    }
    private fun await(met: () -> Boolean) = ui.waitUntil(8_000) { Thread.sleep(20); ui.waitForIdle(); met() }
    private fun node(label: String) = ui.onAllNodes(hasContentDescription(label)).fetchSemanticsNodes().firstOrNull()
    private fun press(label: String) { ui.onAllNodes(hasContentDescription(label)).onFirst().performClick(); ui.waitForIdle() }
    private fun shot(name: String) {
        repeat(8) { Thread.sleep(20); ui.mainClock.advanceTimeBy(100); ui.waitForIdle() }
        val view = (ui.onAllNodes(isRoot()).onFirst().fetchSemanticsNode().root as ViewRootForTest).view
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        ui.runOnUiThread { view.draw(Canvas(image)) }
        val round = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        Canvas(round).drawCircle(image.width / 2f, image.height / 2f, image.width / 2f, Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = BitmapShader(image, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) })
        File("build/screens").apply { mkdirs() }.resolve("$name-$size.png").outputStream().use { round.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Every button is whole on the round screen, and none covers another, the transport or the song's time. */
    private fun fits(buttons: Collection<Button>) {
        shot("buttons-${buttons.size}")
        val pixels = size * 2f
        val ways = buttons.map { LABELS.getValue(it) }
        val circles = (ways + listOf("Previous", "Next")).associateWith { label -> node(label)!!.boundsInRoot }
        for (way in ways) circles.getValue(way).let {
            // The ends of a row reach a little over the edge, with nothing drawn there.
            assertTrue("$way leaves the screen", (it.center - Offset(pixels / 2, pixels / 2)).getDistance() + it.width / 2 <= pixels / 2 + 6)
        }
        val all = circles.entries.toList()
        // The two at the sides are larger than what they show.
        for ((index, one) in all.withIndex()) for (other in all.drop(index + 1)) {
            val room = (one.value.center - other.value.center).getDistance() - (one.value.width + other.value.width) / 2
            assertTrue("${one.key} covers ${other.key} by ${-room} px", room >= -8)
        }
        val time = ui.onAllNodes(hasText("12:34 / 45:12")).fetchSemanticsNodes().first().boundsInRoot
        // What a button shows is about half as wide as the button.
        for (way in ways) assertTrue("$way covers the time", !circles.getValue(way).let { it.deflate(it.width * 0.25f) }.overlaps(time))
        assertTrue("play covers the time", node("Play")!!.boundsInRoot.bottom <= time.top)
    }

    @Test fun `the buttons there are at first fit`() { show(Phone(), listOf(Button.Devices, Button.Volume, Button.Shuffle, Button.Menu)); fits(listOf(Button.Devices, Button.Volume, Button.Shuffle, Button.Menu)) }
    @Test fun `five fit`() = LABELS.keys.filter { it != Button.Lyrics && it != Button.Queue && it != Button.Volume }.let { show(Phone(), it); fits(it) }
    @Test fun `six fit`() = LABELS.keys.filter { it != Button.Lyrics && it != Button.Queue }.let { show(Phone(), it); fits(it) }
    @Test fun `seven fit`() = LABELS.keys.filter { it != Button.Lyrics }.let { show(Phone(), it); fits(it) }

    @Test fun `all fit, and do what they say`() {
        val phone = Phone(); val model = show(phone, Button.entries); fits(LABELS.keys)
        for (label in listOf("Favorite", "Shuffle", "Repeat")) press(label)
        await { phone.done.size == 3 }
        assertEquals(setOf(Command.Favorite("tide", true), Command.Shuffle(true), Command.SetRepeat(Repeat.All)), phone.done.toSet())
        shot("buttons-on")
        // What the phone tells next says the same.
        await { model.now.value.playback.run { favorite && shuffle && repeat == Repeat.All } }
        press("Repeat"); await { phone.done.size == 4 }; assertEquals(Command.SetRepeat(Repeat.One), phone.done.last())
        // Rufin Connect has none of the three for another device.
        ui.runOnUiThread { model.control("d") }
        await { node("Continue on phone") != null }
        for (label in listOf("Favorite", "Shuffle", "Repeat")) assertEquals(label, null, node(label))
    }
}
