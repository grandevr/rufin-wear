package dev.rufinwear.relay

import dev.rufinwear.protocol.LyricLine
import dev.rufinwear.protocol.LyricsState
import dev.rufinwear.protocol.Problem
import dev.rufinwear.protocol.Quality
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Wire
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** The sign-in to the server behind Rufin's source [source]. [token] stands for the password, which is not kept. */
@Serializable
data class MusicSignIn(val source: String, val address: String, val user: String, val salt: String, val token: String)

/** Where the sign-in to the music server is kept. */
interface MusicStore { var musicSignIn: MusicSignIn? }

/** The source Rufin plays from, as far as a sign-in form can be filled in from it. */
data class MusicSource(val id: String, val name: String, val address: String, val user: String, val supported: Boolean)

/** Why there is no song. The message says more where there is more to say. */
class MusicTrouble(val problem: Problem, message: String = "") : IOException(message)

/**
 * The server Rufin's music comes from. Rufin's API plays songs but doesn't give their audio, so the ones the watch
 * keeps are asked of the server itself, with the Subsonic API that Navidrome and others speak.
 */
class MusicServer(private val client: RufinClient, private val store: MusicStore, private val folder: File, private val scope: CoroutineScope) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        // A server that converts a song may take a while before its first byte.
        .readTimeout(40, TimeUnit.SECONDS)
        .build()
    private val lookUp = Lyrics(client)

    /** What Rufin plays from; null before a source was added there. */
    suspend fun source(): MusicSource? {
        val sources = client.get("/api/sources")
        val id = sources.text("selected") ?: return null
        val source = sources.list("sources").firstOrNull { it.text("id") == id } ?: return null
        val supported = source.text("kind") in KINDS
        val saved = if (supported) client.get("/api/sources/edit", "id" to id).obj("preset")?.obj("credentials") else null
        return MusicSource(id, source.text("name").orEmpty(), saved?.text("server_url").orEmpty(), saved?.text("username").orEmpty(), supported)
    }

    /** Signs in, and keeps that when the server agrees. Fails with [MusicTrouble]. */
    suspend fun signIn(source: String, address: String, user: String, password: String) {
        val full = address.trim().trimEnd('/').let { if ("://" in it) it else "https://$it" }
        if (full.toHttpUrlOrNull() == null) throw MusicTrouble(Problem.MusicServerAway, "That address doesn't look right.")
        val salt = ByteArray(12).also(SecureRandom()::nextBytes).hex()
        val signIn = MusicSignIn(source, full, user.trim(), salt, MessageDigest.getInstance("MD5").digest((password + salt).encodeToByteArray()).hex())
        ask(signIn, PING)
        store.musicSignIn = signIn
    }

    fun signOut() { store.musicSignIn = null }

    private fun signedIn(uri: String): Pair<MusicSignIn, String> {
        val signIn = store.musicSignIn ?: throw MusicTrouble(Problem.NoMusicServer)
        val (source, song) = songOf(uri) ?: throw MusicTrouble(Problem.SongRefused)
        if (source != signIn.source) throw MusicTrouble(Problem.NoMusicServer)
        return signIn to song
    }

    fun link(uri: String, quality: Quality): String {
        val (signIn, song) = signedIn(uri)
        return url(signIn, "stream", "id" to song, "format" to if (quality.kbps == null) "raw" else "opus", "maxBitRate" to quality.kbps?.toString()).toString()
    }

    /** A song on its way from the server to [file]. */
    private class Fetch(val link: String, val file: File) {
        /** How much of it is here, and whether that is all or why there is no more. */
        data class State(val size: Long = 0, val whole: Boolean = false, val failure: Throwable? = null)
        val state = MutableStateFlow(State())
        val copy = SecureRandom().nextLong()
        lateinit var job: Job
    }

    private var fetch: Fetch? = null
    private val fetching = Mutex()

    /** The watch takes one song after another, so only the last one asked for is kept here. */
    suspend fun part(uri: String, quality: Quality, offset: Long): Reply.Part {
        val link = link(uri, quality)
        val current = fetching.withLock {
            fetch?.takeIf { it.link == link && it.state.value.failure == null && it.file.exists() } ?: start(link).also { fetch = it }
        }
        val end = offset + PART
        val state = withTimeoutOrNull(PATIENCE) { current.state.first { it.size >= end || it.whole || it.failure != null } } ?: current.state.value
        state.failure?.let { throw it }
        val length = (minOf(state.size, end) - offset).coerceAtLeast(0).toInt()
        val bytes = ByteArray(length)
        if (length > 0) withContext(Dispatchers.IO) { RandomAccessFile(current.file, "r").use { it.seek(offset); it.readFully(bytes) } }
        return Reply.Part(bytes, state.whole && offset + length >= state.size, current.copy)
    }

    private fun start(link: String): Fetch {
        fetch?.job?.cancel()
        // Also what was left when the app was ended in the middle of a song.
        folder.listFiles()?.forEach { it.delete() }
        folder.mkdirs()
        val fetch = Fetch(link, File.createTempFile("song", null, folder))
        fetch.job = scope.launch(Dispatchers.IO) {
            try {
                answer(Request.Builder().url(link)).use { response ->
                    fetch.file.outputStream().use { out ->
                        val source = response.body.byteStream()
                        val buffer = ByteArray(32_768)
                        while (true) {
                            val read = runInterruptible { source.read(buffer) }
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            fetch.state.update { it.copy(size = it.size + read) }
                        }
                    }
                }
                fetch.state.update { if (it.size == 0L) it.copy(failure = MusicTrouble(Problem.SongRefused, "The server sent an empty file.")) else it.copy(whole = true) }
            } catch (failure: Throwable) {
                fetch.state.update { it.copy(failure = failure as? MusicTrouble ?: away(failure)) }
                failure.rethrowCancellation()
            }
        }
        return fetch
    }

    /** The song's lyrics as the server has them, or else as LRCLIB does when Rufin's settings let it ask there. */
    suspend fun lyrics(uri: String): Reply.Lyrics {
        val (signIn, song) = signedIn(uri)
        val structured = try {
            ask(signIn, "getLyricsBySongId", "id" to song).obj("lyricsList")?.list("structuredLyrics").orEmpty()
        } catch (refused: MusicTrouble) {
            // Older servers don't know this question.
            if (refused.problem != Problem.SongRefused) throw refused
            emptyList()
        }
        val own = structured.firstOrNull { it.flag("synced") } ?: structured.firstOrNull()
        if (own != null) {
            val offset = own.long("offset") ?: 0
            val lines = own.list("line").map { LyricLine(it.text("value").orEmpty().trim(), it.long("start")?.let { at -> (at - offset).coerceAtLeast(0) }) }
            found(lines, uri, "").takeIf { it.state == LyricsState.Found }?.let { return it }
        }
        val about = ask(signIn, "getSong", "id" to song).obj("song") ?: return Reply.Lyrics(LyricsState.None, uri = uri)
        return lookUp.of(uri, about.text("title").orEmpty(), about.text("artist").orEmpty(), about.long("duration") ?: 0)
    }

    private suspend fun ask(signIn: MusicSignIn, method: String, vararg query: Pair<String, String?>): JsonObject = runInterruptible(Dispatchers.IO) {
        val text = open(Request.Builder().url(url(signIn, method, *query)), if (method == PING) Problem.MusicServerAway else Problem.SongRefused).text()
        parse(text) ?: throw MusicTrouble(Problem.MusicServerAway, "What answers there isn't a Navidrome or Subsonic server.")
    }

    /** The audio at [request]; a server tells a problem as a page of text instead. */
    private suspend fun answer(request: Request.Builder): Response {
        val response = runInterruptible { open(request, Problem.SongRefused) }
        val type = response.header("Content-Type").orEmpty()
        if (!type.isText()) return response
        parse(response.text())
        throw MusicTrouble(Problem.SongRefused, "The server didn't send the song.")
    }

    /** An answer to [request]. What it means that the server answers with some other failure is [otherwise]. */
    private fun open(request: Request.Builder, otherwise: Problem): Response {
        val response = try { http.newCall(request.header("User-Agent", RufinClient.AGENT).build()).execute() } catch (failure: IOException) { throw away(failure) }
        if (response.isSuccessful) return response
        response.close()
        throw MusicTrouble(when (response.code) {
            401, 403 -> Problem.NoMusicServer
            // It is busy, or what stands before it can't reach it.
            408, 429, 502, 503, 504 -> Problem.MusicServerAway
            else -> otherwise
        }, "The server answered ${response.code}.")
    }

    /** The connection can also end in the middle of an answer. */
    private fun Response.text(): String = try { use { it.body.string() } } catch (failure: IOException) { throw away(failure) }

    /** What the server said; null when it isn't Subsonic's form of an answer. Fails when it says no. */
    private fun parse(text: String): JsonObject? {
        val answer = runCatching { Json.parseToJsonElement(text) as JsonObject }.getOrNull()?.obj("subsonic-response") ?: return null
        val error = answer.obj("error") ?: return answer
        throw when (error.long("code")?.toInt()) {
            40, 41, 44 -> MusicTrouble(Problem.NoMusicServer, "Wrong username or password.")
            else -> MusicTrouble(Problem.SongRefused, error.text("message").orEmpty())
        }
    }

    // The failure itself would name the address with the sign-in in it.
    private fun away(failure: Throwable) = MusicTrouble(Problem.MusicServerAway, if (failure is javax.net.ssl.SSLException) "The server's certificate isn't trusted by this phone." else "")

    private fun url(signIn: MusicSignIn, method: String, vararg query: Pair<String, String?>): HttpUrl {
        val address = signIn.address.toHttpUrlOrNull() ?: throw MusicTrouble(Problem.NoMusicServer)
        return address.newBuilder().addPathSegments("rest/$method.view").apply {
            for ((name, value) in listOf("u" to signIn.user, "t" to signIn.token, "s" to signIn.salt, "v" to "1.16.1", "c" to "RufinWear", "f" to "json", *query)) {
                if (value != null) addQueryParameter(name, value)
            }
        }.build()
    }

    companion object {
        private const val PING = "ping"
        private val KINDS = setOf("navidrome", "subsonic")
        /** Leaves room for the rest of the message. */
        private const val PART = Wire.MAX_REPLY - 1_000L
        /** Shorter than the watch waits for an answer. */
        private const val PATIENCE = 10_000L

        fun String.isText() = startsWith("text/") || startsWith("application/json") || startsWith("application/xml")

        /** The source and the server's own id of the song that Rufin calls [uri]; null for one that isn't on a Subsonic server. */
        internal fun songOf(uri: String): Pair<String, String>? {
            if (!uri.startsWith(TRACK)) return null
            val (source, song) = uri.removePrefix(TRACK).split('/').takeIf { it.size == 2 } ?: return null
            fun plain(text: String) = URLDecoder.decode(text.replace("+", "%2B"), "UTF-8")
            val id = plain(song)
            return KINDS.firstOrNull { id.startsWith("$it:track:") }?.let { plain(source) to id.removePrefix("$it:track:") }
        }
        private const val TRACK = "rufin:source/track/"
        private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    }
}
