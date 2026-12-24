package dev.rufinwear.relay

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import dev.rufinwear.protocol.LyricLine
import dev.rufinwear.protocol.Problem
import dev.rufinwear.protocol.Quality
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.net.URLDecoder
import java.util.EnumSet
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.w3c.dom.Element
import org.xml.sax.InputSource

/** A song as Rufin calls it, by its server's [id], or by [location] where it is a file. */
internal class Song(val uri: String, val id: String, val location: String)

/** The audio of a song. [fits] when it is in the asked quality, or as good as. */
internal class Audio(val stream: InputStream, val fits: Boolean, private val more: Closeable? = null) : Closeable {
    override fun close() { runCatching { stream.close() }; more?.let { runCatching { it.close() } } }
}

/** What has the songs of one of Rufin's sources. Everything here fails with [MusicTrouble]. */
internal interface Server {
    /** Fails when the sign-in doesn't work. */
    suspend fun check()
    suspend fun open(song: Song, quality: Quality): Audio
    /** An address the watch can load the song from, where that needs nothing but the address. */
    suspend fun link(song: Song, quality: Quality): String? = null
    /** The words as the server or the file has them; null for none. */
    suspend fun lyrics(song: Song): List<LyricLine>?
}

/** The lines of [text], with their times where it has some. */
private fun lines(text: String) = lrc(text).ifEmpty { text.lines().map { LyricLine(it.trim()) } }

/** Looks for the words next to the file first, and then in it. */
private suspend fun fileLyrics(location: String, beside: suspend (String) -> Audio, file: suspend () -> Audio): List<LyricLine>? {
    val next = try { beside(location.substringBeforeLast('.') + ".lrc") } catch (failure: MusicTrouble) { if (failure.problem != Problem.SongRefused) throw failure; null }
    return runInterruptible(Dispatchers.IO) {
        try { next?.use { it.stream.readBytes().decodeToString().removePrefix("\uFEFF") } } catch (failure: IOException) { throw away(failure) }
    }?.takeIf { it.isNotBlank() }?.let(::lines) ?: file().let { audio ->
        runInterruptible(Dispatchers.IO) { try { audio.use { tagLyrics(it.stream) } } catch (failure: IOException) { throw away(failure) } }?.let(::lines)
    }
}

/** HTTP as the music servers speak it. */
internal class Web {
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        // A server that converts a song may take a while before its first byte.
        .readTimeout(40, TimeUnit.SECONDS)
        .build()
    private val hasty = http.newBuilder().callTimeout(4, TimeUnit.SECONDS).build()

    suspend fun text(request: Request.Builder, otherwise: Problem): String = runInterruptible(Dispatchers.IO) {
        // The connection can also end in the middle of an answer.
        try { open(request, otherwise).use { it.body.string() } } catch (failure: IOException) { throw failure as? MusicTrouble ?: away(failure) }
    }

    suspend fun json(request: Request.Builder, otherwise: Problem): JsonObject =
        runCatching { Json.parseToJsonElement(text(request.header("Accept", "application/json"), otherwise)) as JsonObject }.getOrElse {
            throw it as? MusicTrouble ?: if (it is kotlinx.coroutines.CancellationException) it else MusicTrouble(Problem.MusicServerAway, "What answers there isn't the music server.")
        }

    /** The audio at [request]. A server tells a problem as a page of text instead, which [explain] may understand. */
    suspend fun audio(request: Request.Builder, fits: Boolean, text: Boolean = false, explain: (String) -> Unit = {}): Audio = runInterruptible(Dispatchers.IO) {
        val response = open(request, Problem.SongRefused)
        if (!text && response.header("Content-Type").orEmpty().isText()) {
            explain(try { response.use { it.body.string() } } catch (failure: IOException) { throw away(failure) })
            throw MusicTrouble(Problem.SongRefused, "The server didn't send the song.")
        }
        Audio(response.body.byteStream(), fits, response)
    }

    /** Whether something answers at [url] within a moment, and what. */
    suspend fun glance(url: HttpUrl): JsonObject? = runInterruptible(Dispatchers.IO) {
        runCatching { hasty.newCall(Request.Builder().url(url).header("Accept", "application/json").build()).execute().use { Json.parseToJsonElement(it.body.string()) as JsonObject } }.getOrNull()
    }

    /** An answer to [request]. What it means that the server answers with some other failure is [otherwise]. */
    private fun open(request: Request.Builder, otherwise: Problem): Response {
        val response = try { http.newCall(request.header("User-Agent", RufinClient.AGENT).build()).execute() } catch (failure: IOException) { throw away(failure) }
        if (response.isSuccessful) return response
        response.close()
        throw when (response.code) {
            401, 403 -> MusicTrouble(Problem.NoMusicServer, if (response.headers("WWW-Authenticate").let { ways -> ways.isNotEmpty() && ways.all { it.startsWith("Digest", ignoreCase = true) } })
                "This server only takes a kind of sign-in (Digest) that Rufin Wear doesn't know." else WRONG)
            // It is busy, or what stands before it can't reach it.
            408, 429, 502, 503, 504 -> MusicTrouble(Problem.MusicServerAway, "The server answered ${response.code}.")
            else -> MusicTrouble(otherwise, "The server answered ${response.code}.")
        }
    }
}

internal const val WRONG = "Wrong username or password."

// The failure itself would name the address with the sign-in in it.
internal fun away(failure: Throwable) = MusicTrouble(Problem.MusicServerAway, if (failure is javax.net.ssl.SSLException) "The server's certificate isn't trusted by this phone." else "")

private fun String.isText() = startsWith("text/") || startsWith("application/json") || startsWith("application/xml")

private fun String.web(): HttpUrl = toHttpUrlOrNull() ?: throw MusicTrouble(Problem.MusicServerAway, "That address doesn't look right.")

private fun HttpUrl.at(path: String, vararg query: Pair<String, String?>): HttpUrl = newBuilder().apply { if (path.isNotEmpty()) addPathSegments(path) }
    .apply { for ((name, value) in query) if (value != null) addQueryParameter(name, value) }.build()

/** Navidrome and others that speak the Subsonic API. */
internal class Subsonic(private val web: Web, private val signIn: MusicSignIn) : Server {
    override suspend fun check() { ask("ping") }

    override suspend fun link(song: Song, quality: Quality) = stream(song, quality).toString()

    // It leaves a song as it is when that is small enough.
    override suspend fun open(song: Song, quality: Quality) = web.audio(Request.Builder().url(stream(song, quality)), fits = true) { parse(it) }

    private fun stream(song: Song, quality: Quality) =
        url("stream", "id" to song.id, "format" to if (quality.kbps == null) "raw" else "opus", "maxBitRate" to quality.kbps?.toString())

    override suspend fun lyrics(song: Song): List<LyricLine>? {
        val structured = try {
            ask("getLyricsBySongId", "id" to song.id).obj("lyricsList")?.list("structuredLyrics").orEmpty()
        } catch (refused: MusicTrouble) {
            // Older servers don't know this question.
            if (refused.problem != Problem.SongRefused) throw refused
            return null
        }
        val own = structured.firstOrNull { it.flag("synced") } ?: structured.firstOrNull() ?: return null
        val offset = own.long("offset") ?: 0
        return own.list("line").map { LyricLine(it.text("value").orEmpty().trim(), it.long("start")?.let { at -> (at - offset).coerceAtLeast(0) }) }
    }

    private suspend fun ask(method: String, vararg query: Pair<String, String?>): JsonObject =
        parse(web.text(Request.Builder().url(url(method, *query)), if (method == "ping") Problem.MusicServerAway else Problem.SongRefused))
            ?: throw MusicTrouble(Problem.MusicServerAway, "What answers there isn't a Navidrome or Subsonic server.")

    /** What the server said; null when it isn't Subsonic's form of an answer. Fails when it says no. */
    private fun parse(text: String): JsonObject? {
        val answer = runCatching { Json.parseToJsonElement(text) as JsonObject }.getOrNull()?.obj("subsonic-response") ?: return null
        val error = answer.obj("error") ?: return answer
        throw when (error.long("code")?.toInt()) {
            40, 41, 44 -> MusicTrouble(Problem.NoMusicServer, WRONG)
            else -> MusicTrouble(Problem.SongRefused, error.text("message").orEmpty())
        }
    }

    private fun url(method: String, vararg query: Pair<String, String?>) =
        signIn.address.web().at("rest/$method.view", "u" to signIn.user, "t" to signIn.token, "s" to signIn.salt, "v" to "1.16.1", "c" to "RufinWear", "f" to "json", *query)
}

/** Jellyfin, and Emby, which it comes from. [MusicSignIn.salt] is the user's id there. */
internal class Jellyfin(private val web: Web, private val signIn: MusicSignIn) : Server {
    override suspend fun check() = Unit

    override suspend fun link(song: Song, quality: Quality) = stream(song, quality).toString()

    override suspend fun open(song: Song, quality: Quality) = web.audio(Request.Builder().url(stream(song, quality)), fits = true)

    private fun stream(song: Song, quality: Quality): HttpUrl {
        val base = base(signIn)
        val who = arrayOf("UserId" to signIn.salt, "DeviceId" to DEVICE, (if (signIn.kind == MusicKind.Emby) "api_key" else "ApiKey") to signIn.token)
        if (quality.kbps == null) return base.at("Audio/${song.id}/stream", "Static" to "true", *who)
        val rate = (quality.kbps!! * 1000).toString()
        // Files of these kinds come as they are when they are small enough.
        return base.at("Audio/${song.id}/universal", *who, "PlaySessionId" to UUID.randomUUID().toString().replace("-", ""), "Container" to "opus,ogg,mp3,aac,m4a,flac",
            "MaxStreamingBitrate" to rate, "AudioBitRate" to rate, "MaxAudioChannels" to "2", "TranscodingContainer" to "ogg", "TranscodingProtocol" to "http", "AudioCodec" to "opus")
    }

    override suspend fun lyrics(song: Song): List<LyricLine>? = try {
        if (signIn.kind == MusicKind.Emby) {
            // Emby has them as subtitles.
            val media = ask("Users/${signIn.salt}/Items/${song.id}").list("MediaSources").firstOrNull()
            media?.list("MediaStreams")?.firstOrNull { it.text("Type") == "Subtitle" }?.let { ask("Items/${song.id}/${media.text("Id")}/Subtitles/${it.long("Index")}/Stream.js") }
                ?.list("TrackEvents")?.map { it.text("Text").orEmpty() to it.long("StartPositionTicks") }
        } else ask("Audio/${song.id}/Lyrics").list("Lyrics").map { it.text("Text").orEmpty() to it.long("Start") }
    } catch (failure: MusicTrouble) {
        if (failure.problem != Problem.SongRefused) throw failure
        null
    }?.let { lines ->
        // Words without times all start at zero there.
        val timed = lines.any { (it.second ?: 0) > 0 }
        lines.map { (text, at) -> LyricLine(text.trim(), at?.takeIf { timed }?.div(10_000)) }
    }

    private suspend fun ask(path: String) = web.json(Request.Builder().url(base(signIn).at(path, (if (signIn.kind == MusicKind.Emby) "api_key" else "ApiKey") to signIn.token)), Problem.SongRefused)

    companion object {
        private const val DEVICE = "rufin-wear"
        private fun base(signIn: MusicSignIn) = signIn.address.web().let { if (signIn.kind == MusicKind.Emby && it.pathSegments.lastOrNull(String::isNotEmpty) != "emby") it.at("emby") else it }

        suspend fun signIn(web: Web, asked: MusicSignIn, password: String): MusicSignIn {
            val name = if (asked.kind == MusicKind.Emby) "Emby" else "MediaBrowser"
            val answer = web.json(Request.Builder().url(base(asked).at("Users/AuthenticateByName"))
                .header(if (asked.kind == MusicKind.Emby) "X-Emby-Authorization" else "Authorization", "$name Client=\"Rufin Wear\", Device=\"Rufin Wear\", DeviceId=\"$DEVICE\", Version=\"1\"")
                .post(buildJsonObject { put("Username", asked.user); put("Pw", password) }.toString().toRequestBody("application/json".toMediaType())), Problem.MusicServerAway)
            val user = answer.obj("User")
            return asked.copy(user = user?.text("Name") ?: asked.user, salt = user?.text("Id") ?: throw MusicTrouble(Problem.MusicServerAway, "What answers there isn't ${asked.kind}."),
                token = answer.text("AccessToken") ?: throw MusicTrouble(Problem.NoMusicServer, WRONG))
        }
    }
}

/** Plex, with the sign-in that Rufin has there and passes on to those it lets in. */
internal class Plex(private val web: Web, private val client: RufinClient, val signIn: MusicSignIn) : Server {
    private class Way(val address: HttpUrl, val token: String, val client: String)
    @Volatile private var way: Way? = null

    override suspend fun check() { way() }

    override suspend fun link(song: Song, quality: Quality) = address(song, quality, way()).toString()

    override suspend fun open(song: Song, quality: Quality): Audio = try { load(song, quality) } catch (failure: MusicTrouble) {
        // The phone went to another network, or Rufin signed in anew.
        if (failure.problem == Problem.SongRefused || way == null) throw failure
        way = null
        load(song, quality)
    }

    private suspend fun load(song: Song, quality: Quality) = web.audio(Request.Builder().url(address(song, quality, way())), fits = true)

    private suspend fun way(): Way = way ?: find().also { way = it }

    private suspend fun find(): Way {
        // Rufin doesn't name the server by itself, but its links to songs do.
        val any = client.get("/api/tracks", "source" to signIn.source, "limit" to 1).list("tracks").firstOrNull()?.text("uri") ?: throw MusicTrouble(Problem.SongRefused, "Rufin has no songs from Plex yet.")
        val page = client.post("/api/share", buildJsonObject { put("target", buildJsonObject { put("Media", any) }); put("options", JsonObject(emptyMap())) }).text("url").orEmpty()
        val server = SERVER.find(page)?.groupValues?.get(1)?.let { URLDecoder.decode(it, "UTF-8") } ?: throw MusicTrouble(Problem.NoMusicServer, "Rufin doesn't say which Plex server it uses.")
        val logins = client.get("/api/sources/plex/logins").list("logins").mapNotNull { it.obj("login") }.filter { login -> login.tokens(server).isNotEmpty() }
        if (logins.isEmpty()) throw MusicTrouble(Problem.NoMusicServer, "Rufin isn't signed in to this Plex server.")
        // Plex asks for this to keep songs, and Rufin's own downloads heed it as well.
        val (login, token) = logins.firstNotNullOfOrNull { login -> login.tokens(server).entries.firstOrNull { login.obj("download_subscriptions")?.flag(it.key) == true }?.let { login to it.value } }
            ?: throw MusicTrouble(Problem.NoMusicServer, "Plex lets only accounts with Plex Pass keep songs.")
        val typed = client.get("/api/sources/edit", "id" to signIn.source).obj("preset")?.obj("plex_settings")?.text("address_override")?.takeIf { it.isNotBlank() }
        val known = login.obj("servers")?.obj(server)
        // Those at home first. Plex's relay doesn't hand out whole songs.
        val addresses = typed?.let(::listOf) ?: known?.list("connections").orEmpty().filter { !it.flag("relay") }.sortedBy { !it.flag("local") }.mapNotNull { it.text("address") }
        val address = addresses.mapNotNull { it.toHttpUrlOrNull() }.firstOrNull { web.glance(it.at("identity"))?.obj("MediaContainer")?.text("machineIdentifier") == server } ?: throw MusicTrouble(Problem.MusicServerAway)
        val way = Way(address, token, login.text("client_id").orEmpty())
        if (known?.flag("owned") != true && web.json(Request.Builder().url(way.url("")), Problem.NoMusicServer).obj("MediaContainer").let { it?.flag("allowSync") != true && it?.long("allowSync") != 1L })
            throw MusicTrouble(Problem.NoMusicServer, "The owner of this Plex server doesn't let you keep songs.")
        return way
    }

    private fun JsonObject.tokens(server: String): Map<String, String> = obj("resources")?.mapNotNull { (profile, servers) -> (servers as? JsonObject)?.text(server)?.let { profile to it } }.orEmpty().toMap()

    private fun Way.url(path: String, vararg query: Pair<String, String?>) = address.at(path.trimStart('/'), *query, "X-Plex-Token" to token, "X-Plex-Client-Identifier" to client)

    private suspend fun media(song: Song, way: Way) =
        web.json(Request.Builder().url(way.url("library/metadata/${song.id}", "includeStreams" to "1", "includeLyrics" to "1")), Problem.SongRefused).obj("MediaContainer")?.list("Metadata")?.firstOrNull()?.list("Media")?.firstOrNull()

    override suspend fun lyrics(song: Song): List<LyricLine>? {
        val way = way()
        val kept = media(song, way)?.list("Part")?.flatMap { it.list("Stream") }.orEmpty().filter { it.long("streamType") == 4L }
        val key = (kept.firstOrNull { it.text("format") == "lrc" || it.text("codec") == "lrc" } ?: kept.firstOrNull())?.text("key") ?: return null
        return plexLyrics(web.text(Request.Builder().url(way.url(key, "format" to "xml")).header("Accept", "application/xml"), Problem.SongRefused))
    }

    private suspend fun address(song: Song, quality: Quality, way: Way): HttpUrl {
        val media = media(song, way)
        val file = media?.list("Part")?.firstOrNull()?.text("key") ?: throw MusicTrouble(Problem.SongRefused)
        val kbps = quality.kbps
        if (kbps == null || (media.long("bitrate") ?: Long.MAX_VALUE) <= kbps) return way.url(file, "download" to "1")
        val session = UUID.randomUUID().toString().replace("-", "")
        val wanted = arrayOf<Pair<String, String?>>("hasMDE" to "1", "path" to "/library/metadata/${song.id}", "mediaIndex" to "0", "partIndex" to "0", "protocol" to "http", "directPlay" to "0", "directStream" to "0",
            "musicBitrate" to "$kbps", "session" to session, "X-Plex-Session-Identifier" to session, "X-Plex-Platform" to "Generic",
            "X-Plex-Client-Profile-Extra" to "add-transcode-target(type=musicProfile&context=streaming&protocol=http&container=ogg&audioCodec=opus)")
        // Plex starts a conversion only after it was asked whether it would.
        val said = web.json(Request.Builder().url(way.url("music/:/transcode/universal/decision", *wanted)), Problem.SongRefused).obj("MediaContainer")
        if (listOf("generalDecisionCode", "transcodeDecisionCode", "mdeDecisionCode").any { (said?.long(it) ?: 0) >= 2000 }) return way.url(file, "download" to "1")
        return way.url("music/:/transcode/universal/start.ogg", *wanted)
    }

    private companion object { val SERVER = Regex("/server/([^/?]+)/") }
}

/** Lyrics as Plex writes them: lines of spans, in XML. */
internal fun plexLyrics(xml: String): List<LyricLine>? {
    val root = try { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(InputSource(StringReader(xml))).documentElement } catch (_: org.xml.sax.SAXException) { return null }
    fun Element.all(name: String) = getElementsByTagName(name).let { found -> List(found.length) { found.item(it) as Element } }
    val timed = root.all("Lyrics").firstOrNull()?.getAttribute("timed") !in setOf("0", "false")
    return root.all("Line").map { line ->
        val spans = line.all("Span")
        LyricLine((line.getAttribute("text") + spans.joinToString("") { it.getAttribute("text") }).trim(), (listOf(line) + spans).firstNotNullOfOrNull { it.getAttribute("startOffset").toLongOrNull() }?.takeIf { timed })
    }
}

/** Files on a WebDAV server. */
internal class Webdav(private val web: Web, private val signIn: MusicSignIn) : Server {
    override suspend fun check() {
        signIn.anywhere { web.text(request(it).header("Depth", "0").method("PROPFIND", null), Problem.MusicServerAway) }
    }

    override suspend fun open(song: Song, quality: Quality) = load(song.location)

    // Such a server may call a song anything, text included.
    private suspend fun load(location: String) = signIn.anywhere { web.audio(request(signIn.moved(location, it)), fits = false, text = true) }

    override suspend fun lyrics(song: Song) = fileLyrics(song.location, ::load) { load(song.location) }

    private fun request(url: String) = Request.Builder().url(url.web()).apply {
        when (signIn.access.way) {
            ShareAccess.PASSWORD -> header("Authorization", Credentials.basic(signIn.user, signIn.token, Charsets.UTF_8))
            ShareAccess.BEARER -> header("Authorization", "Bearer ${signIn.token}")
        }
    }
}

/** Files on a network share of Windows, a NAS or Samba. */
internal class Smb(private val signIn: MusicSignIn) : Server {
    override suspend fun check() = signIn.anywhere { address -> runInterruptible(Dispatchers.IO) { reach(address).use { it.share.list(it.path) }; Unit } }

    override suspend fun open(song: Song, quality: Quality) = load(song.location)

    override suspend fun lyrics(song: Song) = fileLyrics(song.location, ::load) { load(song.location) }

    private suspend fun load(location: String) = signIn.anywhere { address ->
        runInterruptible(Dispatchers.IO) {
            val place = reach(signIn.moved(location, address))
            try {
                val file = place.share.openFile(place.path, EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null)
                Audio(file.inputStream, false) { runCatching { file.close() }; place.close() }
            } catch (failure: Exception) { place.close(); throw told(failure) }
        }
    }

    private class Place(val client: SMBClient, val share: DiskShare, val path: String) : Closeable { override fun close() { runCatching { share.close() }; client.close() } }

    private fun reach(address: String): Place {
        val match = ADDRESS.matchEntire(address) ?: throw MusicTrouble(Problem.MusicServerAway, "That address doesn't look right. It should be like smb://server/share.")
        val (host, port, share, path) = match.destructured
        val client = SMBClient(SmbConfig.builder().withTimeout(20, TimeUnit.SECONDS).withSoTimeout(30, TimeUnit.SECONDS).build())
        try {
            val session = client.connect(host.trim('[', ']'), port.toIntOrNull() ?: SMBClient.DEFAULT_PORT)
                .authenticate(if (signIn.access.way == ShareAccess.ANONYMOUS) AuthenticationContext.guest() else AuthenticationContext(signIn.user, signIn.token.toCharArray(), signIn.access.domain))
            val disk = session.connectShare(share.plain()) as? DiskShare ?: throw MusicTrouble(Problem.MusicServerAway, "That share holds no files.")
            return Place(client, disk, path.trim('/').split('/').joinToString("\\") { it.plain() })
        } catch (failure: Exception) { client.close(); throw told(failure) }
    }

    private fun told(failure: Exception): Throwable = when {
        failure is MusicTrouble || failure is InterruptedException -> failure
        failure !is SMBApiException -> away(failure)
        failure.status.name.let { "LOGON" in it || "PASSWORD" in it || "ACCOUNT" in it || "ACCESS_DENIED" in it } -> MusicTrouble(Problem.NoMusicServer, WRONG)
        failure.status.name.let { "BAD_NETWORK_NAME" in it } -> MusicTrouble(Problem.MusicServerAway, "The server has no share of that name.")
        failure.status.name.let { "NOT_FOUND" in it || "NO_SUCH" in it } -> MusicTrouble(Problem.SongRefused, "The file isn't there any more.")
        else -> away(failure)
    }

    private fun String.plain() = URLDecoder.decode(replace("+", "%2B"), "UTF-8")
    private companion object { val ADDRESS = Regex("smb://(\\[[^]]+]|[^/:]+)(?::(\\d+))?/([^/]+)(/.*)?", RegexOption.IGNORE_CASE) }
}

/** Files on the phone itself. */
internal class OnPhone(private val phone: PhoneMusic) : Server {
    override suspend fun check() = Unit
    override suspend fun open(song: Song, quality: Quality) = load(song.location, song.uri)

    override suspend fun lyrics(song: Song) = fileLyrics(song.location, { load(it, song.uri) }) { load(song.location, song.uri) }

    private suspend fun load(location: String, uri: String) = runInterruptible(Dispatchers.IO) {
        Audio(try { phone.open(location, uri) } catch (failure: IOException) { throw failure as? MusicTrouble ?: MusicTrouble(Problem.SongRefused) } ?: throw MusicTrouble(Problem.SongRefused, "The file isn't there any more."), fits = false)
    }
}

/** Tries the share's addresses in turn: one may be for home and another for elsewhere. */
private suspend fun <T> MusicSignIn.anywhere(work: suspend (address: String) -> T): T {
    var last: MusicTrouble? = null
    for (address in listOf(address) + access.otherAddresses) try { return work(address) } catch (failure: MusicTrouble) { if (failure.problem != Problem.MusicServerAway) throw failure; if (last == null) last = failure }
    throw last!!
}

/** Where the file that Rufin has at [location] is when the share is reached at [address]. */
private fun MusicSignIn.moved(location: String, address: String): String {
    val base = (listOf(this.address) + access.otherAddresses).map { it.trimEnd('/') + "/" }.firstOrNull { location.startsWith(it, ignoreCase = true) } ?: return location
    return address.trimEnd('/') + "/" + location.substring(base.length)
}

internal fun JsonObject.texts(name: String): List<String> = (value(name) as? JsonArray)?.filterIsInstance<JsonPrimitive>()?.map { it.content }.orEmpty()
