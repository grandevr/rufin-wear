package dev.rufinwear.relay

import com.sun.net.httpserver.HttpServer
import dev.rufinwear.protocol.LyricLine
import dev.rufinwear.protocol.LyricWord
import dev.rufinwear.protocol.LyricsState
import dev.rufinwear.protocol.Wire
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsTest {
    private fun json(text: String) = Json.parseToJsonElement(text) as JsonObject

    /** Rufin and LRCLIB, as far as the lyrics of a paired device need them. */
    private val asked = CopyOnWriteArrayList<String>()
    private val answers = mutableMapOf<String, String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { call ->
            asked += call.requestURI.toString()
            val body = answers[call.requestURI.path]?.toByteArray()
            call.sendResponseHeaders(if (body == null) 404 else 200, body?.size?.toLong() ?: -1)
            call.responseBody.use { if (body != null) it.write(body) }
        }
        start()
    }
    private val address = "http://127.0.0.1:${server.address.port}"
    @After fun close() = server.stop(0)
    private val lyrics = Lyrics(RufinClient(object : SignInStore {
        override var signIn: SignIn? = SignIn.Token("t")
        override val address = this@LyricsTest.address
    }), "$address/")

    @Test fun `words and times come as Rufin has them, moved by the offset of the file`() {
        val read = lyrics(json("""{"state":"ready","credit":"Lyrics from LRCLIB","media_uri":"u","display":{"karaoke":true,"show_romanization":true},"document":{"offset_millis":100,"lines":[
            {"text":"Hey you there","start_millis":1100,"cue_lines":[{"text":"Hey you there","cues":[{"start":0,"start_millis":1100},{"start":4,"start_millis":1600},{"start":8,"start_millis":2100}]}]},
            {"text":"","start_millis":5100,"cue_lines":[]},
            {"text":"空","start_millis":9100,"translation":"Sky","pronunciation":"sora","cue_lines":[]}]}}"""))
        assertEquals("Lyrics from LRCLIB", read.credit); assertEquals("u", read.uri)
        assertEquals(listOf(
            LyricLine("Hey you there", 1000, listOf(LyricWord("Hey ", 1000), LyricWord("you ", 1500), LyricWord("there", 2000))),
            LyricLine("", 5000), LyricLine("空", 9000, reading = "sora", translation = "Sky")), read.lines)
    }

    @Test fun `what is not there is told`() {
        for ((state, expected) in listOf("empty" to LyricsState.None, "loading" to LyricsState.Loading, "instrumental" to LyricsState.Instrumental))
            assertEquals(expected, lyrics(json("""{"state":"$state"}""")).state)
        assertEquals(LyricsState.None, lyrics(json("""{"state":"ready","document":{"lines":[{"text":" "}]}}""")).state)
    }

    @Test fun `lyrics too long for one message lose their words' times first`() {
        val cues = (0 until 60).joinToString(",") { """{"start":${it * 5},"start_millis":${it * 100}}""" }
        val line = """{"text":"${"word ".repeat(60)}","start_millis":0,"cue_lines":[{"text":"${"word ".repeat(60)}","cues":[$cues]}]}"""
        val read = lyrics(json("""{"state":"ready","display":{"karaoke":true},"document":{"lines":[${List(200) { line }.joinToString(",")}]}}"""))
        assertTrue(Wire.encode(read).size <= Wire.MAX_REPLY)
        assertEquals(200, read.lines.size); assertTrue(read.lines.all { it.words.isEmpty() && it.startMs == 0L })
    }

    @Test fun `an LRC file reads in the order it is sung`() = assertEquals(
        listOf(LyricLine("Again", 1_500), LyricLine("First <3", 2_050), LyricLine("Again", 63_000)),
        lrc("[ar:Someone]\n[00:01.5][01:03]Again\n[00:02.05] First <3\nno time"))

    private fun playing(title: String) { answers["/api/connect"] = """{"sessions":[{"device":"d","track":{"media_uri":"$title","metadata":{"title":"$title","artist":"A","duration_millis":180400}}}]}""" }

    @Test fun `a paired device's lyrics are looked up once, by its song and length`() = runBlocking {
        playing("One")
        answers["/api/preferences"] = """{"values":{"/external_lyrics_enabled":true,"/private_mode":false}}"""
        answers["/api/get"] = """{"syncedLyrics":"[00:01.00]Hi"}"""
        repeat(2) { val read = lyrics.there("d"); assertEquals(listOf(LyricLine("Hi", 1000)), read.lines); assertEquals("One", read.uri) }
        assertEquals(listOf("/api/get?track_name=One&artist_name=A&duration=180"), asked.filter { it.startsWith("/api/get") })
        playing("Two"); answers.remove("/api/get")
        answers["/api/search"] = """[{"duration":240,"syncedLyrics":"[00:01.00]Live"},{"duration":181,"plainLyrics":"Plain"},{"duration":180,"syncedLyrics":"[00:02.00]Album"}]"""
        assertEquals(listOf(LyricLine("Album", 2000)), lyrics.there("d").lines)
        playing("Three"); answers.remove("/api/search")
        assertEquals(LyricsState.None, lyrics.there("d").state)
    }

    @Test fun `nothing leaves the phone when Rufin may not ask others either`() = runBlocking {
        playing("One"); answers["/api/get"] = """{"plainLyrics":"Hi"}"""
        for (values in listOf(""""/external_lyrics_enabled":false""", """"/external_lyrics_enabled":true,"/private_mode":true""", "")) {
            answers["/api/preferences"] = """{"values":{$values}}"""
            assertEquals(LyricsState.None, lyrics.there("d").state)
        }
        assertTrue(asked.none { it.startsWith("/api/get") })
    }
}
