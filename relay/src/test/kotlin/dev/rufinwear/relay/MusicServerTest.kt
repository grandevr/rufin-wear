package dev.rufinwear.relay

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.rufinwear.protocol.LyricsState
import dev.rufinwear.protocol.Problem
import dev.rufinwear.protocol.Quality
import dev.rufinwear.protocol.Reply
import java.io.ByteArrayOutputStream
import java.io.File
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
                "/api/details" -> call.json("""{"title":"Old"}""")
                "/api/tracks" -> call.json("""{"tracks":[{"uri":"${uri("old")}","title":"Old","artist":"Ada","duration_ms":60000}]}""")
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
    private val store = object : MusicStore { override var musicSignIns = emptyList<MusicSignIn>() }
    private val folder = Files.createTempDirectory("songs").toFile()
    private val music = MusicServer(RufinClient(object : SignInStore {
        override var signIn: SignIn? = SignIn.Token("t")
        override val address = this@MusicServerTest.address
    }), store, folder, scope)
    @After fun close() { scope.cancel(); server.stop(0); folder.deleteRecursively() }

    private fun uri(id: String, source: String = "home%2D1") = "rufin:source/track/$source/navidrome%3Atrack%3A$id"
    private fun trouble(expected: Problem, action: suspend () -> Unit) = try { runBlocking { action() }; fail("It worked") } catch (trouble: MusicTrouble) { assertEquals(expected, trouble.problem) }
    private fun signIn() = runBlocking { music.signIn(home, "$address/", "ada", "secret") }
    private val home = MusicSource("home-1", "Home", "http://nd", "ada", MusicKind.Navidrome)

    @Test fun `the sign-in is filled in from Rufin and keeps no password`() {
        assertEquals(home, runBlocking { music.source() })
        trouble(Problem.NoMusicServer) { music.signIn(home, address, "ada", "guess") }
        assertEquals("a refused sign-in is not kept", emptyList<MusicSignIn>(), store.musicSignIns)
        signIn()
        assertFalse(store.musicSignIns.toString().contains("secret"))
        assertFalse(asked.any { "secret" in it })
        trouble(Problem.MusicServerAway) { music.signIn(home, "$address/elsewhere", "ada", "secret") }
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
        assertTrue("format=raw" in runBlocking { music.link(uri("a"), Quality.Original) })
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
        trouble(Problem.SongRefused) { music.part(uri("a", "removed"), Quality.Standard, 0) }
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
        assertEquals("s 1" to "subsonic:track:t:24+0%", MusicServer.songOf("rufin:source/track/s%201/subsonic%3Atrack%3At%3A24+0%25"))
        assertEquals(null, MusicServer.songOf("file:///song.flac"))
    }

    @Test fun `Plex is reached with the sign-in Rufin passes on`() {
        val plex = MusicSource("plex-1", "Plex", "", "", MusicKind.Plex)
        val uri = "rufin:source/track/plex%2D1/plex%3Atrack%3A7"
        val plain = CopyOnWriteArrayList<String>()
        var pass = true
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val here = "http://127.0.0.1:${server.address.port}"
        server.createContext("/") { call ->
            val query = call.requestURI.query.orEmpty().split('&').associate { it.substringBefore('=') to it.substringAfter('=', "") }
            val path = call.requestURI.path
            plain += "$path?${call.requestURI.query}"
            if (!path.startsWith("/api/") && path != "/identity" && query["X-Plex-Token"] != "server-token") { call.sendResponseHeaders(401, -1); call.close(); return@createContext }
            when (path) {
                "/api/tracks" -> call.json("""{"tracks":[{"uri":"$uri"}]}""")
                "/api/share" -> call.json("""{"url":"$here/web/index.html#!/server/abc/details?key=%2Flibrary%2Fmetadata%2F7"}""")
                "/api/sources/edit" -> call.json("""{"preset":{"plex_settings":{"address_override":null}}}""")
                "/api/sources/plex/logins" -> call.json("""{"logins":[{"name":"ada","login":{"client_id":"rufin","token":"account-token","resources":{"1":{"abc":"server-token"}},"download_subscriptions":{"1":$pass},"servers":{"abc":{"id":"abc","owned":true,"connections":[{"address":"http://127.0.0.1:9/","local":true,"relay":false},{"address":"$here/","local":false,"relay":false}]}}}}]}""")
                "/identity" -> call.json("""{"MediaContainer":{"machineIdentifier":"abc"}}""")
                "/library/metadata/7" -> call.json("""{"MediaContainer":{"Metadata":[{"Media":[{"bitrate":900,"Part":[{"key":"/library/parts/7/1/file.flac","Stream":[{"streamType":2},{"streamType":4,"key":"/library/streams/9","format":"lrc"}]}]}]}]}}""")
                "/library/streams/9" -> { val text = "<MediaContainer><Lyrics timed=\"1\"><Line startOffset=\"5000\" text=\"One\"/></Lyrics></MediaContainer>"; call.responseHeaders.add("Content-Type", "application/xml"); call.sendResponseHeaders(200, text.length.toLong()); call.responseBody.use { it.write(text.toByteArray()) } }
                "/music/:/transcode/universal/decision" -> call.json("""{"MediaContainer":{"generalDecisionCode":1001}}""")
                "/library/parts/7/1/file.flac", "/music/:/transcode/universal/start.ogg" -> { call.responseHeaders.add("Content-Type", "audio/ogg"); call.sendResponseHeaders(200, 0); call.responseBody.use { it.write(song, 0, 1000) } }
                else -> { call.sendResponseHeaders(404, -1); call.close() }
            }
        }
        server.start()
        val music = MusicServer(RufinClient(object : SignInStore { override var signIn: SignIn? = SignIn.Token("t"); override val address = here }), store, folder, scope)
        try {
            pass = false
            trouble(Problem.NoMusicServer) { music.signIn(plex, "", "", "") }
            pass = true
            runBlocking {
                music.signIn(plex, "", "", "")
                assertFalse("the token stays with Rufin", "token\"" in store.musicSignIns.toString() || "server-token" in store.musicSignIns.toString())
                assertEquals(1000, music.part(uri, Quality.Standard, 0).bytes.size)
                assertTrue(plain.any { "start.ogg" in it && "musicBitrate=160" in it })
                assertTrue(plain.indexOfFirst { "decision" in it } < plain.indexOfFirst { "start.ogg" in it })
                assertTrue("/library/parts/7/1/file.flac?download=1" in music.link(uri, Quality.Original))
                assertEquals(listOf(5000L to "One"), music.lyrics(uri).lines.map { it.startMs to it.text })
            }
            assertFalse("only the server's own token goes there", plain.any { "account-token" in it })
        } finally { server.stop(0) }
    }

    @Test fun `a share is asked at the address that was typed, not only at Rufin's`() {
        val share = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val here = "http://127.0.0.1:${share.address.port}"
        share.createContext("/") { call -> if (call.requestMethod == "PROPFIND") { call.sendResponseHeaders(207, -1); call.close() } else { call.responseHeaders.add("Content-Type", "audio/flac"); call.sendResponseHeaders(200, 0); call.responseBody.use { it.write(call.requestURI.path.toByteArray()) } } }
        val rufin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/details") { call -> call.json("""{"sections":[{"fields":[{"copy":true,"value":"http://127.0.0.1:9/dav/A%20b/c.flac"}]}]}""") }
        }
        share.start(); rufin.start()
        val music = MusicServer(RufinClient(object : SignInStore { override var signIn: SignIn? = SignIn.Token("t"); override val address = "http://127.0.0.1:${rufin.address.port}" }), store, folder, scope)
        try {
            runBlocking { music.signIn(MusicSource("nas", "NAS", "http://127.0.0.1:9/dav/", "ada", MusicKind.Webdav), "$here/music", "ada", "x") }
            assertEquals("/music/A b/c.flac", runBlocking { music.part("rufin:source/track/nas/file%3A1", Quality.Original, 0) }.bytes.decodeToString())
        } finally { share.stop(0); rufin.stop(0) }
    }

    @Test fun `files are made smaller before they are given out`() {
        val file = File.createTempFile("rufin", ".flac").apply { writeBytes(song) }
        var small = true
        val phone = object : PhoneMusic {
            override fun open(path: String, uri: String) = if (path == "/music/a.flac") file.inputStream() else null
            override suspend fun shrink(from: File, to: File, kbps: Int) = small.also { if (it) to.writeBytes(from.readBytes().copyOf(kbps)) }
        }
        val rufin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/details") { call ->
                val asked = call.requestBody.readBytes().decodeToString()
                call.json("""{"sections":[{"fields":[{"copy":false,"value":"/not this"},{"copy":true,"value":"/music/${if ("gone" in asked) "gone" else "a"}.flac"}${if ("cue" in asked) """,{"copy":true,"value":"/music/a.cue"}""" else ""}]}]}""")
            }
            start()
        }
        val music = MusicServer(RufinClient(object : SignInStore { override var signIn: SignIn? = SignIn.Token("t"); override val address = "http://127.0.0.1:${rufin.address.port}" }), store, folder, scope, phone)
        try {
            assertEquals(160, runBlocking { music.part("file:///music/a.flac", Quality.Standard, 0) }.bytes.size)
            assertEquals("", runBlocking { music.link("file:///music/a.flac", Quality.Standard) })
            assertEquals(89_000, runBlocking { music.part("file:///music/a.flac", Quality.Original, 0) }.bytes.size)
            small = false
            val part = runBlocking { music.part("rufin:document/0a1b", Quality.Small, 0) }
            assertArrayEquals("one that can't be made smaller comes as it is", song.copyOf(89_000), part.bytes)
            trouble(Problem.SongRefused) { music.part("file:///music/gone.flac", Quality.Small, 0) }
            trouble(Problem.SongRefused) { music.part("file:///music/cue.flac", Quality.Small, 0) }
        } finally { rufin.stop(0); file.delete() }
    }

    /** Against real servers behind a real Rufin: set RUFIN_LIVE_URL and RUFIN_LIVE_TOKEN, and RUFIN_LIVE_MUSIC_PASSWORD, which all of them take. */
    @Test fun `real servers hand over a song`() = runBlocking {
        val password = System.getenv("RUFIN_LIVE_MUSIC_PASSWORD")
        org.junit.Assume.assumeTrue(password != null)
        val client = RufinClient(object : SignInStore {
            override var signIn: SignIn? = SignIn.Token(System.getenv("RUFIN_LIVE_TOKEN"))
            override val address = System.getenv("RUFIN_LIVE_URL")
        })
        val phone = object : PhoneMusic {
            override fun open(path: String, uri: String) = File(path).takeIf { it.exists() }?.inputStream()
            override suspend fun shrink(from: File, to: File, kbps: Int) = false
        }
        val music = MusicServer(client, store, folder, scope, phone)
        for (id in client.get("/api/sources").list("sources").map { it.text("id")!! }) {
            client.post("/api/sources/select", buildJsonObject { put("id", id) })
            val source = music.source()!!
            if (source.kind != MusicKind.Local) {
                try { music.signIn(source, source.address, source.user, "guess"); fail("${source.kind} takes any password") } catch (refused: MusicTrouble) { assertEquals("${source.kind}: $refused", Problem.NoMusicServer, refused.problem) }
                music.signIn(source, source.address, source.user, password)
            }
            // Its test music has lyrics in files next to the songs of this album.
            val uri = client.get("/api/tracks", "source" to id, "limit" to 20).list("tracks").first { it.text("album") == "Harbour Lights" && it.long("track_number") == 1L }.text("uri")!!
            val file = File(System.getenv("RUFIN_LIVE_MUSIC") ?: "/root/live/music").walk().filter { it.extension == "flac" }.map { it.readBytes() }.toList()
            for (quality in Quality.entries) {
                val got = ByteArrayOutputStream()
                while (true) { val part = music.part(uri, quality, got.size().toLong()); got.write(part.bytes); if (part.last) break }
                val link = music.link(uri, quality)
                println("${source.kind} $quality: ${got.size()} ${String(got.toByteArray(), 0, 4)} linked=${link.isNotEmpty()}")
                assertTrue(String(got.toByteArray(), 0, 4) == "OggS" && quality != Quality.Original || file.any { it.contentEquals(got.toByteArray()) })
                if (link.isNotEmpty()) assertTrue(java.net.URL(link).readBytes().size > 10_000)
            }
            assertEquals("${source.kind}", listOf(5_000L to "Line 1 of the slow tide", 10_000L to "Line 2 of the slow tide"), music.lyrics(uri).lines.take(2).map { it.startMs to it.text })
            println("${source.kind} lyrics: found")
        }
    }
}
