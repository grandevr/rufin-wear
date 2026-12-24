package dev.rufinwear.relay

import dev.rufinwear.protocol.LyricLine
import dev.rufinwear.protocol.LyricWord
import dev.rufinwear.protocol.LyricsState
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Wire
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** The words of a song: from Rufin for what the phone plays, and from LRCLIB for what a paired device plays. */
internal class Lyrics(private val client: RufinClient, private val lrclib: String = LRCLIB) {
    /** The lyrics of the phone's song, which Rufin takes from the file, its server or its lyrics providers. */
    suspend fun here(): Reply.Lyrics {
        // Rufin looks them up only once someone wants to see them; asking again does nothing.
        client.post("/api/lyrics", JsonObject(emptyMap()))
        repeat(LOOKS) {
            val found = lyrics(client.get("/api/lyrics"))
            if (found.state != LyricsState.Loading) return found
            delay(LOOK)
        }
        return Reply.Lyrics(LyricsState.Loading)
    }

    private var last: Reply.Lyrics? = null

    /**
     * The lyrics of the song [peer] plays from a queue of its own. Rufin gives lyrics only for what it plays itself,
     * so this asks where Rufin asks by default, and only when Rufin may as well.
     */
    suspend fun there(peer: String): Reply.Lyrics {
        val session = client.get("/api/connect").list("sessions").firstOrNull { it.text("device") == peer }
        // For a moment after a change Rufin knows no more than the title.
        val track = session?.obj("track") ?: return Reply.Lyrics(if (session?.text("title").isNullOrEmpty()) LyricsState.None else LyricsState.Loading)
        val uri = track.text("media_uri")
        val about = track.obj("metadata")
        val title = about?.text("title").orEmpty()
        val artist = about?.text("artist").orEmpty()
        val none = Reply.Lyrics(LyricsState.None, uri = uri)
        if (title.isBlank() || artist.isBlank()) return none
        last?.let { if (uri != null && it.uri == uri) return it }
        if (!allowed()) return none
        return lookedUp(uri, title, artist, (about?.long("duration_millis") ?: 0) / 1000).also { last = it }
    }

    /** The lyrics of any song [seconds] long, looked up only when Rufin may as well. */
    suspend fun of(uri: String, title: String, artist: String, seconds: Long): Reply.Lyrics =
        if (title.isBlank() || artist.isBlank() || !allowed()) Reply.Lyrics(LyricsState.None, uri = uri) else lookedUp(uri, title, artist, seconds)

    private suspend fun lookedUp(uri: String?, title: String, artist: String, seconds: Long) =
        lookUp(title, artist, seconds)?.let { lrclib(it).copy(uri = uri) } ?: Reply.Lyrics(LyricsState.None, uri = uri)

    /** Whether Rufin's settings let it ask others for lyrics. */
    private suspend fun allowed(): Boolean {
        val values = client.get("/api/preferences").obj("values") ?: return false
        fun on(name: String) = values.entries.firstOrNull { it.key.substringAfterLast('/') == name }?.let { JsonObject(mapOf(name to it.value)).flag(name) }
        return on("external_lyrics_enabled") == true && on("private_mode") != true
    }

    private suspend fun lookUp(title: String, artist: String, seconds: Long): JsonObject? {
        val exact = ask("api/get", "track_name" to title, "artist_name" to artist, "duration" to seconds.takeIf { it > 0 }?.toString()) as? JsonObject
        if (exact != null) return exact
        val similar = (ask("api/search", "track_name" to title, "artist_name" to artist) as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
            // Another recording's words may be the same, but not its times.
            .filter { seconds <= 0 || kotlin.math.abs((it.number("duration") ?: 0.0) - seconds) <= CLOSE }
        return similar.firstOrNull { !it.text("syncedLyrics").isNullOrBlank() } ?: similar.firstOrNull()
    }

    private suspend fun ask(path: String, vararg query: Pair<String, String?>): JsonElement? {
        val url = lrclib.toHttpUrl().newBuilder().addPathSegments(path).apply { query.forEach { (name, value) -> if (value != null) addQueryParameter(name, value) } }.build()
        return runInterruptible(Dispatchers.IO) {
            try {
                http.newCall(Request.Builder().url(url).header("User-Agent", RufinClient.AGENT).build()).execute().use {
                    if (it.code == 404) null else if (!it.isSuccessful) throw IOException("LRCLIB answered ${it.code}")
                    else runCatching { Json.parseToJsonElement(it.body.string()) }.getOrNull()
                }
            } catch (failure: IOException) {
                throw IllegalStateException("Couldn't look up the lyrics", failure)
            }
        }
    }

    private val http by lazy { OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).callTimeout(8, TimeUnit.SECONDS).build() }

    private companion object {
        const val LRCLIB = "https://lrclib.net/"
        const val LOOK = 250L
        const val LOOKS = 48
        const val CLOSE = 3
    }
}

/** Rufin's lyrics of what it plays. */
internal fun lyrics(json: JsonObject): Reply.Lyrics {
    val uri = json.text("media_uri")
    val document = json.obj("document")
    val state = when (json.text("state")) {
        "ready" -> LyricsState.Found
        "loading" -> LyricsState.Loading
        "instrumental" -> LyricsState.Instrumental
        else -> LyricsState.None
    }
    if (state != LyricsState.Found || document == null) return Reply.Lyrics(if (state == LyricsState.Found) LyricsState.None else state, uri = uri)
    val display = json.obj("display")
    // What the file says its times are off by.
    val offset = document.long("offset_millis") ?: 0
    fun JsonObject.start() = long("start_millis")?.let { (it - offset).coerceAtLeast(0) }
    val lines = document.list("lines").map { line ->
        // Two voices at once highlight as one line.
        val sung = line.list("cue_lines").singleOrNull()?.takeIf { display?.flag("karaoke") == true }
        LyricLine(
            text = line.text("text").orEmpty().replace(SPACES, " ").trim(),
            startMs = line.start(),
            words = sung?.let { words(it.text("text").orEmpty(), it.list("cues").mapNotNull { cue -> cue.start()?.let { at -> (cue.long("start") ?: 0).toInt() to at } }) }.orEmpty(),
            reading = if (display?.flag("show_romanization") == true) line.obj("reading")?.text("romanization") ?: line.text("pronunciation").orEmpty() else "",
            translation = line.text("translation").orEmpty(),
        )
    }
    return found(lines, uri, json.text("credit").orEmpty())
}

private fun words(text: String, cues: List<Pair<Int, Long>>): List<LyricWord> = cues.mapIndexedNotNull { index, (from, at) ->
    val start = if (index == 0) 0 else from.coerceIn(0, text.length)
    val end = (cues.getOrNull(index + 1)?.first ?: text.length).coerceIn(start, text.length)
    // Files with word times often have a space on both sides of each.
    text.substring(start, end).replace(SPACES, " ").let { if (start == 0 || text[start - 1].isWhitespace()) it.trimStart() else it }
        .takeIf { it.isNotEmpty() }?.let { LyricWord(it, at) }
}

/** An answer of LRCLIB. */
internal fun lrclib(json: JsonObject): Reply.Lyrics {
    if (json.flag("instrumental")) return Reply.Lyrics(LyricsState.Instrumental)
    val lines = json.text("syncedLyrics")?.let(::lrc)?.ifEmpty { null } ?: json.text("plainLyrics").orEmpty().lines().map { LyricLine(it.trim()) }
    return found(lines, null, "Lyrics from LRCLIB")
}

/** The lines of an LRC file; a line may stand at several times. */
internal fun lrc(text: String): List<LyricLine> = text.lines().flatMap { line ->
    val times = generateSequence(TIME.matchAt(line, 0)) { TIME.matchAt(line, it.range.last + 1) }.toList()
    val words = line.substring(times.lastOrNull()?.range?.let { it.last + 1 } ?: 0).replace(WORD_TIME, "").replace(SPACES, " ").trim()
    times.map { time ->
        val (minutes, seconds, part) = time.destructured
        LyricLine(words, minutes.toLong() * 60_000 + seconds.toLong() * 1000 + part.padEnd(3, '0').take(3).toLong())
    }
}.sortedBy { it.startMs }

private val SPACES = Regex("""\s+""")
private val TIME = Regex("""\[(\d{1,3}):(\d\d)(?:[.:](\d{1,3}))?]\s*""")
private val WORD_TIME = Regex("""<\d{1,3}:\d\d(?:[.:]\d{1,3})?>""")

/** Lyrics that hold a word, in the form that fits one message. */
internal fun found(lines: List<LyricLine>, uri: String?, credit: String): Reply.Lyrics {
    val whole = lines.dropWhile { it.text.isEmpty() && it.startMs == null }.dropLastWhile { it.text.isEmpty() && it.startMs == null }
    if (whole.all { it.text.isEmpty() }) return Reply.Lyrics(LyricsState.None, uri = uri)
    fun with(change: (LyricLine) -> LyricLine) = Reply.Lyrics(LyricsState.Found, whole.map(change), uri, credit)
    return sequenceOf(with { it }, with { it.copy(words = emptyList()) }, with { it.copy(words = emptyList(), reading = "", translation = "") })
        .firstOrNull { Wire.encode(it).size <= Wire.MAX_REPLY }
        ?: Reply.Lyrics(LyricsState.Found, whole.take(MANY).map { LyricLine(it.text.take(LONG), it.startMs) }, uri, credit)
}

private const val MANY = 400
private const val LONG = 100
