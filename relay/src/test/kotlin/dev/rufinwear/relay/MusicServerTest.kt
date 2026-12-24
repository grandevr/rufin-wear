package dev.rufinwear.relay

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.rufinwear.protocol.LyricsState
import dev.rufinwear.protocol.Problem
import dev.rufinwear.protocol.Quality
import dev.rufinwear.protocol.Reply
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Songs from a stand-in for the music server, with a stand-in for Rufin next to it. */
class MusicServerTest {
    private val song = Random(1).nextBytes(250_000)
    private val asked = CopyOnWriteArrayList<String>()
    @Volatile private var breaks = false
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        createContext("/") { call ->
            val query = call.requestURI.query.orEmpty().split('&').associate { it.substringBefore('=') to it.substringAfter('=', "") }
            asked += call.requestURI.toString()
            fun subsonic(body: String) = call.json("""{"subsonic-response":{"status":"ok"$body}}""")
            when (val path = call.requestURI.path) {
                "/api/sources" -> call.json("""{"selected":"home-1","sources":[{"id":"home-1","name":"Home","kind":"navidrome"}]}""")
                "/api/sources/edit" -> call.json("""{"preset":{"credentials":{"server_url":"http://nd","username":"ada"}}}""")
                "/api/preferences" -> call.json("""{"values":{"/external_lyrics_enabled":false}}""")
                else -> if (!path.startsWith("/rest/")) { call.sendResponseHeaders(404, -1); call.close() }
                else if (query["t"] != MessageDigest.getInstance("MD5").digest("secret${query["s"]}".toByteArray()).joinToString("") { "%02x".format(it) })
                    subsonic(""","error":{"code":40,"message":"Wrong"}""")
                else when (path) {
                    "/rest/stream.view" -> if (query["id"] in setOf("broken", "busy")) { call.sendResponseHeaders(if (query["id"] == "busy") 503 else 500, -1); call.close() } else if (query["id"] == "gone") subsonic(""","error":{"code":70,"message":"data not found"}""") else {
                        call.responseHeaders.add("Content-Type", "audio/ogg")
                        call.sendResponseHeaders(200, 0)
                        call.responseBody.write(song, 0, 100_000); call.responseBody.flush()
                        Thread.sleep(150)
                        if (breaks) throw java.io.IOException("cut off")
                        call.responseBody.use { it.write(song, 100_000, song.size - 100_000) }
                    }
                    "/rest/getLyricsBySongId.view" -> if (query["id"] in setOf("broken", "old")) { call.sendResponseHeaders(404, -1); call.close() } else subsonic(""","lyricsList":{"structuredLyrics":[{"synced":false,"line":[{"value":"plain"}]},{"synced":true,"offset":100,"line":[{"start":1100,"value":"One"},{"start":2100,"value":"Two"}]}]}""")
                    else -> subsonic("")
                }
            }
        }
        start()
    }
    private fun HttpExchange.json(text: String) { responseHeaders.add("Content-Type", "application/json"); sendResponseHeaders(200, text.length.toLong()); responseBody.use { it.write(text.toByteArray()) } }
    private val address = "http://127.0.0.1:${server.address.port}"
    private val scope = CoroutineScope(Dispatchers.Default)
    private val store = object : MusicStore { override var musicSignIn: MusicSignIn? = null }
    private val folder = Files.createTempDirectory("songs").toFile()
    private val music = MusicServer(RufinClient(object : SignInStore {
        override var signIn: SignIn? = SignIn.Token("t")
        override val address = this@MusicServerTest.address
    }), store, folder, scope)
    @After fun close() { scope.cancel(); server.stop(0); folder.deleteRecursively() }

    private fun uri(id: String, source: String = "home%2D1") = "rufin:source/track/$source/navidrome%3Atrack%3A$id"
    private fun trouble(expected: Problem, action: suspend () -> Unit) = try { runBlocking { action() }; fail("It worked") } catch (trouble: MusicTrouble) { assertEquals(expected, trouble.problem) }
    private fun signIn() = runBlocking { music.signIn("home-1", "$address/", "ada", "secret") }

    @Test fun `the sign-in is filled in from Rufin and keeps no password`() {
        assertEquals(MusicSource("home-1", "Home", "http://nd", "ada", true), runBlocking { music.source() })
        trouble(Problem.NoMusicServer) { music.signIn("home-1", address, "ada", "guess") }
        assertEquals("a refused sign-in is not kept", null, store.musicSignIn)
        signIn()
        assertFalse(store.musicSignIn.toString().contains("secret"))
        assertFalse(asked.any { "secret" in it })
        trouble(Problem.MusicServerAway) { music.signIn("home-1", "$address/elsewhere", "ada", "secret") }
    }

    @Test fun `a song comes whole in pieces, and is asked of the server once`() {
        trouble(Problem.NoMusicServer) { music.part(uri("a"), Quality.Standard, 0) }
        signIn()
        val got = ByteArrayOutputStream()
        runBlocking { while (true) { val part = music.part(uri("a"), Quality.Standard, got.size().toLong()); got.write(part.bytes); if (part.last) break } }
        assertArrayEquals(song, got.toByteArray())
        val streams = asked.filter { "stream" in it }
        assertEquals(1, streams.size)
        assertTrue(streams[0], "format=opus" in streams[0] && "maxBitRate=160" in streams[0])
        assertTrue("format=raw" in music.link(uri("a"), Quality.Original))
        // The next song takes the place of this one.
        runBlocking { music.part(uri("b"), Quality.Standard, 0) }
        assertEquals(1, folder.listFiles()!!.size)
    }

    @Test fun `a song that breaks off is never taken for a whole one, and can be asked for again`() {
        signIn(); breaks = true
        runBlocking { music.part(uri("a"), Quality.Standard, 0) }
        trouble(Problem.MusicServerAway) { music.part(uri("a"), Quality.Standard, 89_000) }
        breaks = false
        assertEquals(89_000, runBlocking { music.part(uri("a"), Quality.Standard, 89_000) }.bytes.size)
    }

    @Test fun `what isn't there is told apart from a server that isn't`() {
        signIn()
        trouble(Problem.SongRefused) { music.part(uri("gone"), Quality.Standard, 0) }
        trouble(Problem.SongRefused) { music.part(uri("broken"), Quality.Standard, 0) }
        trouble(Problem.MusicServerAway) { music.part(uri("busy"), Quality.Standard, 0) }
        assertEquals("a server that doesn't know the question", LyricsState.None, runBlocking { music.lyrics(uri("old")) }.state)
        trouble(Problem.NoMusicServer) { music.part(uri("a", "other"), Quality.Standard, 0) }
        trouble(Problem.SongRefused) { music.part("file:///song.flac", Quality.Standard, 0) }
        server.stop(0)
        trouble(Problem.MusicServerAway) { music.part(uri("a"), Quality.Standard, 0) }
    }

    @Test fun `lyrics come with their times`() {
        signIn()
        val lyrics: Reply.Lyrics = runBlocking { music.lyrics(uri("a")) }
        assertEquals(LyricsState.Found, lyrics.state)
        assertEquals(listOf(1000L to "One", 2000L to "Two"), lyrics.lines.map { it.startMs to it.text })
    }

    @Test fun `an id keeps its colons, pluses and percent signs`() {
        assertEquals("s 1" to "t:24+0%", MusicServer.songOf("rufin:source/track/s%201/subsonic%3Atrack%3At%3A24+0%25"))
        assertEquals(null, MusicServer.songOf("rufin:source/track/s/jellyfin%3Atrack%3A1"))
    }

    /** Against a real Navidrome behind a real Rufin: set RUFIN_LIVE_URL and RUFIN_LIVE_TOKEN, and RUFIN_LIVE_MUSIC_PASSWORD. */
    @Test fun `a real server hands over a song`() = runBlocking {
        val password = System.getenv("RUFIN_LIVE_MUSIC_PASSWORD")
        org.junit.Assume.assumeTrue(password != null)
        val client = RufinClient(object : SignInStore {
            override var signIn: SignIn? = SignIn.Token(System.getenv("RUFIN_LIVE_TOKEN"))
            override val address = System.getenv("RUFIN_LIVE_URL")
        })
        val music = MusicServer(client, store, folder, scope)
        val source = music.source()!!
        assertTrue(source.supported)
        music.signIn(source.id, source.address, source.user, password)
        val uri = client.get("/api/tracks", "limit" to 1).list("tracks").first().text("uri")!!
        for (quality in Quality.entries) {
            val got = ByteArrayOutputStream()
            while (true) { val part = music.part(uri, quality, got.size().toLong()); got.write(part.bytes); if (part.last) break }
            assertEquals(if (quality == Quality.Original) "fLaC" else "OggS", String(got.toByteArray(), 0, 4))
        }
        // Its test music has lyrics in files next to the songs.
        assertEquals(LyricsState.Found, music.lyrics(uri).state)
    }
}
