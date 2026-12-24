package dev.rufinwear.wear

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.platform.ViewRootForTest
import dev.rufinwear.protocol.Command
import dev.rufinwear.protocol.LyricLine
import dev.rufinwear.protocol.LyricsState
import dev.rufinwear.protocol.Node
import dev.rufinwear.protocol.Playable
import dev.rufinwear.protocol.Playback
import dev.rufinwear.protocol.Problem
import dev.rufinwear.protocol.Quality
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.Row
import dev.rufinwear.protocol.State
import dev.rufinwear.protocol.Status
import dev.rufinwear.wear.ui.RemoteApp
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A player that only remembers what it was told. */
class SilentPlayer : WatchPlayer {
    override val playback = MutableStateFlow<Playing?>(null)
    val commands = CopyOnWriteArrayList<Command>()
    var songs = emptyList<SavedSong>()
    override fun play(songs: List<SavedSong>, start: Int, shuffle: Boolean) {
        this.songs = songs
        tell(Playback(Status.Playing, songs[start].title, songs[start].artist, uri = songs[start].uri, art = songs[start].art, durationMs = 200_000, positionMs = 61_000,
            volume = 0.4f, shuffle = shuffle, canSeek = true, queuePosition = start, queueTotal = songs.size, queueRevision = -1))
    }
    fun tell(what: Playback) { playback.value = Playing(what, android.os.SystemClock.elapsedRealtime()) }
    override fun command(command: Command) { commands += command }
    override fun pause() { playback.value?.let { tell(it.playback.copy(status = Status.Paused)) } }
    override fun queue() = Reply.QueueRows(songs.mapIndexed { index, song -> Row("q$index", song.title, song.artist, song.art, uri = song.uri) }, 0, playback.value?.playback?.queuePosition, songs.size)
}

/** For tests of what has nothing to do with the watch's own music. */
fun nothingSaved() = OnWatch(Saved(RuntimeEnvironment.getApplication()), SilentPlayer(), MutableStateFlow(null)) {}

/** Songs saved to the watch, from a phone and a Wi-Fi that can be made to fail, and playing them without either. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w228dp-h228dp-small-notlong-round-watch-xhdpi", application = android.app.Application::class)
class SavedTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun close() = scope.cancel()

    private val album = Row("a1", "Night Drive", "Ada Vale", "u:one", Node.Album(1), Playable.Page(Node.Album(1)))
    private fun song(id: String) = Row(id, "Song $id", "Ada Vale", "u:$id", play = Playable.Track(id), uri = id)
    private fun audio(id: String) = Random(id.hashCode()).nextBytes(200_000)

    private open inner class Phone : PhoneLink {
        val asked = CopyOnWriteArrayList<Request>()
        @Volatile var tracks = listOf("one", "two", "three")
        @Volatile var copy = 1L
        @Volatile var away = false
        open fun part(request: Request.SongPart): Reply {
            val whole = audio(request.uri)
            val end = minOf(whole.size, request.offset.toInt() + 89_000)
            return Reply.Part(whole.copyOfRange(request.offset.toInt(), end), end == whole.size, copy)
        }
        override suspend fun ask(request: Request): Reply {
            asked += request
            if (away) throw TroubleException(Trouble.NoPhone)
            return when (request) {
                is Request.Watch -> { if (request.since == 1L) kotlinx.coroutines.delay(200); Reply.Current(State(1, Playback(Status.Playing, "Phone song", "Artist", uri = "p", durationMs = 180_000, volume = 0.5f))) }
                is Request.Browse -> when (request.node) {
                    Node.Albums -> Reply.Page(listOf(album), false)
                    is Node.Album -> tracks.drop(request.offset).let { left -> Reply.Page(left.take(2).map(::song), left.size > 2) }
                    else -> Reply.Page(emptyList(), false)
                }
                is Request.SongLink -> Reply.Link("http://server/${request.uri}")
                is Request.SongPart -> part(request)
                is Request.SongLyrics -> Reply.Lyrics(LyricsState.Found, listOf(LyricLine("Words of ${request.uri}", 1000)), request.uri)
                is Request.Art -> Reply.Image(cover(request.key))
                else -> Reply.Done
            }
        }
        override suspend fun openOnPhone() = Unit
    }

    private fun cover(key: String) = java.io.ByteArrayOutputStream().also { out ->
        Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            for (x in 0 until 64) for (y in 0 until 64) setPixel(x, y, android.graphics.Color.HSVToColor(floatArrayOf((key.hashCode() and 0xff) + x * 1.5f, 0.7f, 0.4f + y / 110f)))
        }.compress(Bitmap.CompressFormat.PNG, 100, out)
    }.toByteArray()

    private class NoWifi : Shortcut {
        override suspend fun open() = false
        override fun connect(url: URL): HttpURLConnection = throw IOException()
        override fun close() = Unit
    }
    /** A Wi-Fi with a server behind it that answers with [type] and breaks off after [until] bytes. */
    private inner class FakeWifi(val type: String = "audio/ogg", val until: Int = Int.MAX_VALUE) : Shortcut {
        var opened = 0
        var closed = 0
        val loaded = CopyOnWriteArrayList<String>()
        override suspend fun open(): Boolean { opened++; return true }
        override fun close() { closed++ }
        override fun connect(url: URL) = object : HttpURLConnection(url) {
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getResponseCode() = 200
            override fun getContentType() = type
            override fun getContentLengthLong() = -1L
            override fun getInputStream(): java.io.InputStream {
                loaded += url.path.drop(1)
                val bytes = audio(url.path.drop(1))
                var at = 0
                return object : java.io.InputStream() {
                    override fun read(): Int = throw UnsupportedOperationException()
                    override fun read(into: ByteArray, from: Int, count: Int): Int {
                        if (at >= until) throw IOException("cut off")
                        if (at == bytes.size) return -1
                        val now = minOf(count, bytes.size - at); bytes.copyInto(into, from, at, at + now); at += now; return now
                    }
                }
            }
        }
    }

    private val saved = Saved(RuntimeEnvironment.getApplication())
    private fun saver(phone: PhoneLink, wifi: Shortcut = NoWifi()) = Saver(phone, saved, { Quality.Standard }, wifi)
    private fun checkSongs(vararg ids: String) {
        assertEquals(ids.toSet(), saved.contents.value.songs.values.filter { it.here }.map { it.uri }.toSet())
        for (id in ids) assertArrayEquals(audio(id), saved.audio(id).readBytes())
    }

    @Test fun `an album comes over the phone with covers and words, and is there after a restart`() = runBlocking {
        val phone = Phone()
        saved.add(album)
        assertEquals(Saver.Outcome.Done, saver(phone).run())
        checkSongs("one", "two", "three")
        assertEquals("Words of two", saved.lyrics("two")!!.lines.single().text)
        assertNotNull(saved.cover("u:three"))
        val again = Saved(RuntimeEnvironment.getApplication())
        assertEquals(saved.contents.value, again.contents.value)
        assertTrue(again.holds(album))
        // A song that is on two lists stays until both are gone.
        saved.add(song("two"))
        saved.remove(album)
        checkSongs("two")
        assertFalse(saved.audio("one").exists())
        saved.removeSingle("two")
        assertEquals(Contents(), saved.contents.value)
        assertEquals("nothing is left behind", emptyList<File>(), File(RuntimeEnvironment.getApplication().filesDir, "saved").walk().filter { it.isFile && it.name != "index.json" }.toList())
    }

    @Test fun `a phone that starts a song over never leaves a mix of two copies`() = runBlocking {
        val phone = object : Phone() {
            override fun part(request: Request.SongPart): Reply {
                if (request.offset > 100_000 && copy == 1L) { copy = 2; return Reply.Part(ByteArray(500), false, 2) }
                return super.part(request)
            }
        }
        saved.add(song("one"))
        assertEquals(Saver.Outcome.Done, saver(phone).run())
        checkSongs("one")
    }

    @Test fun `the Wi-Fi is used where it leads to the server, and the phone where it breaks`() = runBlocking {
        val phone = Phone()
        val wifi = FakeWifi()
        saved.add(album)
        assertEquals(Saver.Outcome.Done, saver(phone, wifi).run())
        checkSongs("one", "two", "three")
        assertEquals("opened once for all", 1, wifi.opened)
        assertTrue("and let go of", wifi.closed > 0)
        assertTrue(phone.asked.none { it is Request.SongPart })

        saved.remove(album); saved.add(album)
        val broken = FakeWifi(until = 65_536)
        assertEquals(Saver.Outcome.Done, saver(phone, broken).run())
        checkSongs("one", "two", "three")
        assertEquals("not tried for each song", 1, broken.loaded.size)

        saved.remove(album); saved.add(album)
        assertEquals("a sign-in page is no song", Saver.Outcome.Done, saver(phone, FakeWifi("text/html")).run())
        checkSongs("one", "two", "three")
    }

    @Test fun `a phone that is away is waited for, and a missing sign-in is told`() = runBlocking {
        val phone = Phone().apply { away = true }
        saved.add(album)
        val saver = saver(phone)
        assertEquals(Saver.Outcome.Later, saver.run())
        assertEquals(Trouble.NoPhone, saver.progress.value!!.trouble)
        phone.away = false
        assertEquals(Saver.Outcome.Done, saver.run())
        checkSongs("one", "two", "three")

        saved.add(song("four"))
        val signedOut = object : Phone() { override suspend fun ask(request: Request) = if (request is Request.SongLink || request is Request.SongLyrics) Reply.Failed(Problem.NoMusicServer) else super.ask(request) }
        assertEquals(Saver.Outcome.Stopped, saver(signedOut).run())
    }

    @Test fun `a song the server doesn't have is passed over, and a renewed list follows the playlist`() = runBlocking {
        val phone = object : Phone() { override fun part(request: Request.SongPart) = if (request.uri == "two") Reply.Failed(Problem.SongRefused) else super.part(request) }
        saved.add(album)
        assertEquals(Saver.Outcome.Done, saver(phone).run())
        checkSongs("one", "three")
        assertFalse(saved.contents.value.busy)
        val before = phone.asked.size
        phone.tracks = listOf("three", "four")
        saved.renew(saved.contents.value.lists.single().key)
        assertEquals(Saver.Outcome.Done, saver(phone).run())
        checkSongs("three", "four")
        assertEquals("what is here is not asked for again", listOf("four"), phone.asked.drop(before).filterIsInstance<Request.SongPart>().map { it.uri }.distinct())
    }

    @Test fun `a playlist that is gone doesn't keep the rest from being saved`() = runBlocking {
        val gone = Row("p9", "Gone", "", null, Node.Playlist(9), Playable.Page(Node.Playlist(9)))
        val phone = object : Phone() {
            override suspend fun ask(request: Request) = if ((request as? Request.Browse)?.node == Node.Playlist(9)) Reply.Failed(Problem.Failed, "No such playlist") else super.ask(request)
        }
        saved.add(album); saved.add(gone)
        val saver = saver(phone)
        assertEquals("the playlist is tried again later", Saver.Outcome.Later, saver.run())
        checkSongs("one", "two", "three")
        assertEquals("No such playlist", (saver.progress.value!!.trouble as Trouble.Rufin).message)
        saved.remove(gone)
        assertEquals(Saver.Outcome.Done, saver.run())
    }

    @Test fun `a song that starts over at the same place is news, and one that only went on is not`() {
        val told = Playing(Playback(Status.Playing, "One", positionMs = 0, durationMs = 180_000), 1_000)
        assertTrue(told.tells(told.playback.copy(positionMs = 60_000), 61_000))
        assertFalse("repeated", told.tells(told.playback, 181_000))
        assertFalse("another song", told.tells(told.playback.copy(title = "Two"), 1_000))
        val paused = told.copy(playback = told.playback.copy(status = Status.Paused, positionMs = 5_000))
        assertTrue(paused.tells(paused.playback, 99_000))
    }

    // On the screen.

    private val player = SilentPlayer()
    private val saving = MutableStateFlow<Saving?>(null)
    private fun show(phone: Phone): RemoteModel {
        val app = RuntimeEnvironment.getApplication()
        val saver = saver(phone)
        val model = RemoteModel(phone, Settings(app), Pins(app), OnWatch(saved, player, saver.progress) { scope.launch { saver.run() } })
        scope.launch { model.follow(MutableStateFlow(false)) }
        ui.setContent { RemoteApp(model, false) }
        return model
    }
    private fun await(text: String) = ui.waitUntil(10_000) { Thread.sleep(20); ui.waitForIdle(); ui.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }
    private fun scrollTo(text: String) { ui.onAllNodes(hasScrollAction()).onLast().performScrollToNode(hasText(text)); ui.waitForIdle() }
    private fun tap(text: String) { ui.onAllNodes(hasText(text)).onLast().performClick(); ui.waitForIdle() }
    private fun shot(name: String) = File("build/screens").apply { mkdirs() }.resolve("saved-$name.png").outputStream().use { out ->
        Thread.sleep(300); ui.waitForIdle()
        val view = (ui.onAllNodes(isRoot()).onLast().fetchSemanticsNode().root as ViewRootForTest).view
        ui.runOnUiThread { Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it).apply { drawColor(android.graphics.Color.BLACK) }) }.compress(Bitmap.CompressFormat.PNG, 100, out) }
    }

    @Test fun `an album is saved from its row and plays with the phone gone`() {
        val phone = Phone()
        val model = show(phone); await("Phone song")
        ui.onAllNodes(isRoot()).onFirst().performTouchInput { swipeLeft() }; ui.waitForIdle()
        scrollTo("Albums"); tap("Albums"); await("Night Drive")
        ui.onAllNodes(hasText("Night Drive")).onLast().performTouchInput { longClick() }; ui.waitForIdle()
        scrollTo("Save to watch"); shot("options"); tap("Save to watch")
        ui.waitUntil(10_000) { saved.contents.value.run { songs.size == 3 && !busy } }
        tap("Night Drive"); await("Song one"); shot("album"); ui.onAllNodes(hasContentDescription("On this watch")).onLast().performClick()
        await("Check for changes".also { scrollTo("Check for changes") }); scrollTo("Night Drive"); shot("list")
        phone.away = true
        scrollTo("Song two"); tap("Song two")
        assertEquals(listOf("one", "two", "three"), player.songs.map { it.uri })
        assertTrue(model.now.value.onWatch)
        await("Song two"); await("1:01 · Watch"); shot("player")
        // Its buttons act on the watch, and its words and queue are here too.
        model.next(); model.seekTo(5_000); model.turnVolume(0.1f)
        assertEquals(listOf(Command.Next, Command.SeekTo(5_000)), player.commands.take(2).toList())
        assertEquals(0.5f, (player.commands[2] as Command.Volume).value, 0.001f)
        runBlocking { assertEquals("Words of two", model.lyrics(model.now.value.song!!).lines.single().text); model.readQueue() }
        assertEquals(1, model.queued!!.rows.current)
        val key = model.queued!!.rows.rows[2].key
        ui.runOnUiThread { model.moveInQueue(key, -2) }; ui.waitForIdle()
        assertEquals(Command.QueueMove(2, "three", 0), player.commands.last())
        assertTrue(phone.asked.none { it is Request.Do || it is Request.Queue })
        // Past the time a lost phone is forgiven, the player still stands.
        Thread.sleep(6_000); await("Song two")
        model.control(null); await("On this watch"); shot("no-phone"); tap("On this watch")
        await("3 songs"); shot("home")
    }

    @Test fun `a pick from the library takes over from the watch`() {
        val phone = Phone()
        runBlocking { saved.add(album); saver(phone).run() }
        val model = show(phone); await("Phone song")
        ui.runOnUiThread { model.playHere(saved.contents.value.songs.values.toList()) }
        await("Song one")
        ui.runOnUiThread { model.play(Playable.Track("p")) }
        await("Phone song")
        assertEquals(Status.Paused, player.playback.value!!.playback.status)
    }
}
