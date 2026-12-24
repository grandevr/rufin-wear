package dev.rufinwear.wear

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Shader
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import dev.rufinwear.protocol.Command
import dev.rufinwear.protocol.Node
import dev.rufinwear.protocol.Playable
import dev.rufinwear.protocol.Playback
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.Row
import dev.rufinwear.protocol.State
import dev.rufinwear.protocol.Status
import dev.rufinwear.wear.ui.RemoteApp
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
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
import org.robolectric.shadows.ShadowLooper

/** Changes the queue, saves a song and opens what was played last, on a small and a large watch. */
@OptIn(ExperimentalTestApi::class)
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class PlaylistAndQueueTest(private val size: Int) {
    companion object {
        @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name = "{0}dp") fun sizes() = listOf(arrayOf<Any>(192), arrayOf<Any>(228))
    }

    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun close() = scope.cancel()

    /** A phone with a queue that changes as Rufin's does: a moment after it was asked to. */
    private class Phone(vararg songs: String, playing: Int = 1) : PhoneLink {
        val asked = CopyOnWriteArrayList<Request>()
        val songs = songs.toMutableList()
        @Volatile var slow = 60L
        @Volatile var holds = false
        @Volatile var gap = false
        @Volatile var jumped: String? = null
        @Volatile var state = State(1, Playback(Status.Paused, songs[playing], "Artist", uri = "u:${songs[playing]}", art = "a${songs[playing]}", durationMs = 180_000, positionMs = 50_000, canSeek = true,
            volume = 0.5f, queuePosition = playing, queueTotal = songs.size, queueRevision = 1))
        fun change(position: Int? = state.playback.queuePosition) {
            state = state.copy(revision = state.revision + 1, playback = state.playback.copy(queuePosition = position, queueTotal = songs.size, queueRevision = state.playback.queueRevision + 1))
        }
        val edits get() = asked.mapNotNull { (it as? Request.Do)?.command }
        override suspend fun openOnPhone() = Unit
        override suspend fun ask(request: Request): Reply {
            asked += request
            return when (request) {
                is Request.Watch -> { if (request.since == state.revision) delay(150); Reply.Current(state) }
                is Request.Queue -> { if (gap) throw TroubleException(Trouble.NoPhone); val now = songs.toList(); val at = state.playback.queuePosition; delay(slow); Reply.QueueRows(now.mapIndexed { i, it -> Row("q$i", it, "Artist", "a$it", uri = "u:$it") }, 0, at, now.size) }
                is Request.Art -> Reply.Image(cover(request.key))
                is Request.Do -> { edit(request.command); Reply.Done }
                is Request.AddToPlaylist -> Reply.Added(if (holds) 0 else 1)
                is Request.Browse -> Reply.Page(when (request.node) {
                    Node.Recent -> listOf("Harbour Lights", "Rooms Without Doors", "Zimní zahrada").mapIndexed { i, it -> Row("album$i", it, "Artist", "a$it", Node.Album(i.toLong()), Playable.Page(Node.Album(i.toLong()))) }
                    is Node.AddTo -> listOf("Evening walk", "Morning coffee", "Road trip", "For the kitchen").mapIndexed { i, it -> Row("p$i", it, art = "a$it", open = Node.Playlist(i + 10L)) }
                    is Node.Album -> listOf(Row("t", "A track of the album", uri = "x"))
                    else -> emptyList()
                }, false)
                else -> Reply.Done
            }
        }
        private suspend fun edit(command: Command) {
            delay(slow)
            val at = state.playback.queuePosition!!
            when (command) {
                is Command.QueueRemove -> {
                    check("u:${songs[command.position]}" == command.uri) { "${command.uri} is not at ${command.position} in $songs" }
                    songs.removeAt(command.position); change(if (command.position < at) at - 1 else at)
                }
                is Command.QueueMove -> {
                    check("u:${songs[command.position]}" == command.uri) { "${command.uri} is not at ${command.position} in $songs" }
                    val playing = songs[at]
                    val song = songs.removeAt(command.position)
                    val before = command.before ?: (songs.size + 1)
                    songs.add(if (before > command.position) before - 1 else before, song); change(songs.indexOf(playing))
                }
                is Command.Jump -> jumped = songs[command.position]
                else -> Unit
            }
        }
        private fun cover(key: String): ByteArray {
            val image = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            Canvas(image).apply {
                drawColor(Color.HSVToColor(floatArrayOf((key.hashCode() and 0xffff) % 360f, 0.55f, 0.8f)))
                drawCircle(44f, 22f, 26f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.HSVToColor(floatArrayOf((key.hashCode() * 7 and 0xffff) % 360f, 0.7f, 0.5f)) })
            }
            return ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        }
    }

    private fun show(phone: Phone): RemoteModel {
        RuntimeEnvironment.setQualifiers("w${size}dp-h${size}dp-small-notlong-round-watch-xhdpi")
        val model = RemoteModel(phone, Settings(RuntimeEnvironment.getApplication()), Pins(RuntimeEnvironment.getApplication()), nothingSaved())
        scope.launch { model.follow(MutableStateFlow(false)) }
        ui.setContent { RemoteApp(model, false) }
        await(hasText(phone.state.playback.title))
        return model
    }
    private fun await(matcher: SemanticsMatcher, there: Boolean = true) = until(matcher.description) { ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() == there }
    private fun until(what: String, holds: () -> Boolean) = try {
        ui.waitUntil(10_000) { Thread.sleep(20); ui.waitForIdle(); holds() }
    } catch (failure: ComposeTimeoutException) { shot("failed-" + what.filter(Char::isLetterOrDigit).takeLast(40)); throw AssertionError("Not so: $what", failure) }
    private fun swipe(how: TouchInjectionScope.() -> Unit) { ui.onAllNodes(isRoot()).onFirst().performTouchInput(how); ui.waitForIdle() }
    private fun openQueue() { swipe { swipeUp(startY = bottom * 0.8f, endY = bottom * 0.2f) }; await(hasContentDescription("Play"), there = false); await(hasScrollToIndexAction()) }
    private fun row(text: String) = ui.onAllNodes(hasText(text)).onLast()
    private fun scrollTo(matcher: SemanticsMatcher) { ui.onAllNodes(hasScrollToIndexAction()).onLast().performScrollToNode(matcher); ui.waitForIdle() }
    /** The time that delays outside the screen go by. */
    private fun pass(seconds: Long) { ui.runOnIdle { }; ShadowLooper.idleMainLooper(seconds, TimeUnit.SECONDS); ui.waitForIdle() }
    private fun player() = await(hasContentDescription("Play"))
    /** Part of the way, so the buttons show. */
    private fun reveal(text: String) { scrollTo(hasText(text)); row(text).performTouchInput { swipeLeft(startX = right * 0.8f, endX = right * 0.4f, durationMillis = 700) }; ui.waitForIdle() }
    private fun flick(text: String) { scrollTo(hasText(text)); row(text).performTouchInput { swipeLeft(startX = right * 0.95f, endX = right * 0.02f, durationMillis = 250) }; ui.waitForIdle() }

    private fun shot(name: String) {
        repeat(8) { Thread.sleep(30); ui.mainClock.advanceTimeBy(60); ui.waitForIdle() }
        val view = (ui.onAllNodes(isRoot()).onLast().fetchSemanticsNode().root as ViewRootForTest).view
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        ui.runOnUiThread { view.draw(Canvas(image)) }
        val round = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        Canvas(round).drawCircle(image.width / 2f, image.height / 2f, image.width / 2f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = BitmapShader(image, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) })
        File("build/screens").apply { mkdirs() }.resolve("$name-$size.png").outputStream().use { round.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun `a song swiped away leaves the queue, and can be brought back until then`() {
        val phone = Phone("One", "Two", "Three", "Four", "Five"); val model = show(phone)
        openQueue(); shot("queue-edit")
        flick("Four"); await(hasText("Undo")); shot("queue-undo")
        assertEquals("nothing has happened yet", emptyList<Command>(), phone.edits)
        ui.onAllNodes(hasText("Undo")).onFirst().performClick(); await(hasText("Undo"), there = false); await(hasText("Four"))
        assertEquals(null, model.removing)
        flick("Four"); await(hasText("Undo"))
        pass(4)
        until("it is gone") { phone.songs == listOf("One", "Two", "Three", "Five") }
        await(hasText("Four"), there = false); scrollTo(hasText("Queue · 4"))
        assertEquals(listOf(Command.QueueRemove(3, "u:Four")), phone.edits)
        shot("queue-removed")
    }

    @Test fun `closing the queue takes the swiped song out at once`() {
        val phone = Phone("One", "Two", "Three", "Four"); show(phone)
        openQueue(); flick("Three"); await(hasText("Undo"))
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }; player()
        until("it is gone") { phone.songs == listOf("One", "Two", "Four") }
    }

    @Test fun `the button moves a song up again and again, until it plays next`() {
        val phone = Phone("One", "Two", "Three", "Four", "Five", "Six"); phone.slow = 250; val model = show(phone)
        openQueue(); reveal("Five"); await(hasContentDescription("Move up")); shot("queue-reveal")
        fun height() = ui.onAllNodes(hasContentDescription("Remove")).onFirst().fetchSemanticsNode().boundsInRoot.center.y
        val before = height()
        repeat(2) {
            ui.onAllNodes(hasContentDescription("Move up")).onFirst().performClick(); ui.waitForIdle()
            assertEquals("the button stays under the finger", before, height(), 12f)
        }
        // Shown before the phone answers.
        assertEquals(listOf("One", "Two", "Five", "Three", "Four", "Six"), model.queued!!.rows.rows.map { it.title })
        until("moved") { phone.songs == listOf("One", "Two", "Five", "Three", "Four", "Six") }
        // It plays next now, so there is no way further up.
        await(hasContentDescription("Move up"), there = false); shot("queue-moved")
        until("read again") { model.queued?.edited == false }
        assertEquals(phone.songs, model.queued!!.rows.rows.map { it.title })
        assertEquals(1, model.queued!!.rows.current)
    }

    @Test fun `holding a song offers the same, without a swipe`() {
        val phone = Phone("One", "Two", "Three", "Four", "Five", playing = 2); val model = show(phone)
        openQueue()
        fun pick(song: String, option: String) {
            scrollTo(hasText(song)); row(song).performTouchInput { longClick() }; await(hasText("Play"))
            if (option == "Play next") shot("queue-options")
            scrollTo(hasText(option)); ui.onAllNodes(hasText(option)).onLast().performClick(); ui.waitForIdle()
            until("made") { model.queued?.edited == false }
        }
        pick("Five", "Play next"); until("next") { phone.songs == listOf("One", "Two", "Three", "Five", "Four") }
        pick("One", "Play next"); until("one from before comes again") { phone.songs == listOf("Two", "Three", "One", "Five", "Four") }
        pick("One", "Move down"); until("down") { phone.songs == listOf("Two", "Three", "Five", "One", "Four") }
        until("the same song plays") { model.now.value.state!!.playback.queuePosition == 1 && model.queued!!.rows.current == 1 }
        pick("Two", "Remove"); await(hasText("Undo")); pass(4)
        until("out") { phone.songs == listOf("Three", "Five", "One", "Four") }
    }

    @Test fun `a song picked right after a change is the one that was tapped`() {
        val phone = Phone("One", "Two", "Three", "Four", "Five"); phone.slow = 400; val model = show(phone)
        openQueue()
        ui.runOnUiThread {
            model.moveInQueue(model.queued!!.rows.rows[4].key, -2)
            assertEquals("Five", model.queued!!.rows.rows[2].title)
            model.jump(2)
        }
        until("it plays") { phone.jumped != null }
        assertEquals("Five", phone.jumped)
    }

    @Test fun `a queue that changed during a gap in the connection is read once that is over`() {
        val phone = Phone("One", "Two", "Three"); val model = show(phone)
        openQueue()
        phone.gap = true
        val before = phone.asked.count { it is Request.Queue }
        phone.songs.add(2, "New"); phone.change()
        until("it was asked for") { phone.asked.count { it is Request.Queue } > before }
        phone.gap = false
        pass(3); await(hasText("Queue · 4"))
        assertEquals(phone.songs, model.queued!!.rows.rows.map { it.title })
    }

    @Test fun `the ways back still work from the queue`() {
        val phone = Phone("One", "Two", "Three", "Four"); show(phone)
// From the middle of a row, not only from the edge of the screen.
        openQueue(); scrollTo(hasText("Three")); row("Three").performTouchInput { swipeRight(startX = right * 0.2f) }; ui.waitForIdle(); player()
        openQueue(); scrollTo(hasText("Queue ·", substring = true))
        swipe { swipeDown(startY = bottom * 0.3f, endY = bottom * 0.95f) }; player()
        await(hasText("Queue ·", substring = true), there = false)
        assertEquals(emptyList<Command>(), phone.edits)
    }

    @Test fun `beside the player a swipe to the left leads back and changes nothing`() {
        Settings(RuntimeEnvironment.getApplication()).swipeRight = Swipe.Queue
        val phone = Phone("One", "Two", "Three", "Four"); show(phone)
        swipe { swipeRight() }; await(hasText("Queue ·", substring = true))
        scrollTo(hasText("Three")); row("Three").performTouchInput { swipeLeft() }; ui.waitForIdle(); player()
        pass(5); Thread.sleep(300)
        assertEquals(emptyList<Command>(), phone.edits)
    }

    @Test fun `the song that plays is added to a playlist`() {
        val phone = Phone("One", "Two"); show(phone)
        fun add() {
            swipe { swipeDown(startY = bottom * 0.15f, endY = bottom * 0.8f) }; await(hasText("Playback"))
            scrollTo(hasText("Add to playlist")); shot("menu-add"); row("Add to playlist").performClick(); await(hasText("Evening walk")); shot("add-to")
            row("Evening walk").performClick(); ui.waitForIdle()
        }
        add(); await(hasText("Added to Evening walk")); shot("added"); player()
        assertEquals(Request.AddToPlaylist(10, "u:Two"), phone.asked.last { it is Request.AddToPlaylist })
        assertTrue("the playlist itself does not play", phone.asked.none { it is Request.Play })
        phone.holds = true; ui.mainClock.advanceTimeBy(2_500); ui.waitForIdle()
        add(); await(hasText("Already in Evening walk"))
    }

    @Test fun `what was played last is at the top of the library`() {
        val phone = Phone("One", "Two"); show(phone)
        swipe { swipeLeft() }; await(hasText("Recently played")); shot("library-recent")
        ui.onAllNodes(hasContentDescription("Rooms Without Doors, Artist")).onFirst().performClick(); await(hasText("A track of the album"))
    }
}
