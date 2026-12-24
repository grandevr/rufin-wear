package dev.rufinwear.relay

import dev.rufinwear.protocol.LyricsState
import dev.rufinwear.protocol.Problem
import dev.rufinwear.protocol.Quality
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Wire
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** What the audio of a source's songs is asked of. The names are Rufin's. */
enum class MusicKind { Navidrome, Subsonic, Jellyfin, Emby, Plex, Webdav, Smb, Local;
    /** Files as they are, which nothing makes smaller on the way. */
    val files get() = this == Webdav || this == Smb || this == Local
    companion object { fun of(name: String?) = entries.firstOrNull { it.name.equals(name, ignoreCase = true) } }
}

/**
 * The sign-in to what is behind Rufin's source [source]. [token] stands for the password, which is not kept; only a
 * WebDAV or SMB share needs the password itself each time.
 */
@Serializable
data class MusicSignIn(val source: String, val address: String, val user: String, val salt: String = "", val token: String = "",
    val kind: MusicKind = MusicKind.Navidrome, val access: ShareAccess = ShareAccess())

/** How a share is reached, as Rufin's settings of it say. */
@Serializable
data class ShareAccess(val otherAddresses: List<String> = emptyList(), val domain: String = "", val way: String = PASSWORD) {
    companion object { const val PASSWORD = "password"; const val ANONYMOUS = "anonymous"; const val BEARER = "bearer" }
}

/** Where the sign-ins are kept, one for a source. */
interface MusicStore { var musicSignIns: List<MusicSignIn> }

/** The source Rufin plays from, as far as a sign-in form can be filled in from it. [kind] is null for one whose songs can't be had. */
data class MusicSource(val id: String, val name: String, val address: String, val user: String, val kind: MusicKind?, val access: ShareAccess = ShareAccess())

/** Why there is no song. The message says more where there is more to say. */
class MusicTrouble(val problem: Problem, message: String = "") : IOException(message)

/** What only the phone itself can do for the songs. */
interface PhoneMusic {
    /** The file of the song [uri], which Rufin says is at [path]; null when it isn't there. Fails with [MusicTrouble] when this app may not read it. */
    fun open(path: String, uri: String): InputStream?
    /** Makes [from] into a smaller file [to]; false when it is small already or can't be read. */
    suspend fun shrink(from: File, to: File, kbps: Int): Boolean
}

/**
 * Where Rufin's music comes from. Rufin's API plays songs but doesn't give their audio, so the ones the watch keeps are
 * asked of the server, share or folder they are on.
 */
class MusicServer(private val client: RufinClient, private val store: MusicStore, private val folder: File, private val scope: CoroutineScope,
    private val phone: PhoneMusic? = null) {
    private val web = Web()
    private val lookUp = Lyrics(client)

    /** What Rufin plays from; null before a source was added there. */
    suspend fun source(): MusicSource? {
        val sources = client.get("/api/sources")
        val id = sources.text("selected") ?: return null
        val source = sources.list("sources").firstOrNull { it.text("id") == id } ?: return null
        val kind = MusicKind.of(source.text("kind"))
        val preset = if (kind == null || kind == MusicKind.Local) null else client.get("/api/sources/edit", "id" to id).obj("preset")
        val saved = preset?.obj("credentials")
        val share = preset?.obj("file_settings")
        return MusicSource(id, source.text("name").orEmpty(), (share?.text("url") ?: saved?.text("server_url")).orEmpty(), (share ?: saved)?.text("username").orEmpty(), kind,
            if (share == null) ShareAccess() else ShareAccess(share.texts("alternate_urls"), share.text("domain").orEmpty(), share.text("authentication") ?: ShareAccess.PASSWORD))
    }

    /** Signs in, and keeps that when the server agrees. Fails with [MusicTrouble]. */
    suspend fun signIn(source: MusicSource, address: String, user: String, password: String) {
        val kind = source.kind ?: throw MusicTrouble(Problem.SongRefused)
        val full = address.trim().let { if ("://" in it || kind == MusicKind.Plex) it else if (kind == MusicKind.Smb) "smb://$it" else "https://$it" }
        // Rufin tells where files are by its own address, which may not be the one typed here.
        val access = if (kind.files) source.access.copy(otherAddresses = (source.access.otherAddresses + source.address).filter { it.isNotEmpty() && it != full }.distinct()) else source.access
        val asked = MusicSignIn(source.id, if (kind.files) full else full.trimEnd('/'), user.trim(), kind = kind, access = access)
        val signIn = when (kind) {
            MusicKind.Navidrome, MusicKind.Subsonic -> {
                val salt = ByteArray(12).also(SecureRandom()::nextBytes).hex()
                asked.copy(salt = salt, token = MessageDigest.getInstance("MD5").digest((password + salt).encodeToByteArray()).hex())
            }
            MusicKind.Jellyfin, MusicKind.Emby -> Jellyfin.signIn(web, asked, password)
            MusicKind.Webdav, MusicKind.Smb -> asked.copy(token = password)
            MusicKind.Plex, MusicKind.Local -> asked
        }
        server(signIn).check()
        store.musicSignIns = store.musicSignIns.filter { it.source != source.id } + signIn
    }

    fun signOut(source: String) { store.musicSignIns = store.musicSignIns.filter { it.source != source } }

    private var plex: Plex? = null
    private fun server(signIn: MusicSignIn): Server = when (signIn.kind) {
        MusicKind.Navidrome, MusicKind.Subsonic -> Subsonic(web, signIn)
        MusicKind.Jellyfin, MusicKind.Emby -> Jellyfin(web, signIn)
        // It remembers what Rufin told it, and which of the server's addresses answers.
        MusicKind.Plex -> plex?.takeIf { it.signIn == signIn } ?: Plex(web, client, signIn).also { plex = it }
        MusicKind.Webdav -> Webdav(web, signIn)
        MusicKind.Smb -> Smb(signIn)
        MusicKind.Local -> OnPhone(phone ?: throw MusicTrouble(Problem.SongRefused))
    }

    /** Whether Rufin has to be awake for the audio of [uri]: it knows where files are, and signs in to Plex. */
    fun needsRufin(uri: String): Boolean = songOf(uri)?.let { (source, _) -> store.musicSignIns.firstOrNull { it.source == source } }?.kind.let { it == null || it.files || it == MusicKind.Plex }

    private suspend fun signedIn(uri: String): Pair<Server, Song> {
        val track = songOf(uri)
        // A song from a folder of the phone goes by its own address.
        if (track == null) return if (LOCAL.any(uri::startsWith)) server(LOCAL_SIGN_IN) to Song(uri, "", location(uri)) else throw MusicTrouble(Problem.SongRefused)
        val (source, id) = track
        val signIn = store.musicSignIns.firstOrNull { it.source == source }
            ?: when (MusicKind.of(client.get("/api/sources").list("sources").firstOrNull { it.text("id") == source }?.text("kind"))) {
                null -> throw MusicTrouble(Problem.SongRefused, "Rufin doesn't share songs from this source.")
                MusicKind.Local -> LOCAL_SIGN_IN
                else -> throw MusicTrouble(Problem.NoMusicServer)
            }
        return server(signIn) to Song(uri, id.substringAfter(":track:"), if (signIn.kind.files) location(uri) else "")
    }

    /** Where a file is, which Rufin tells among what else it knows about the song. */
    private suspend fun location(uri: String): String {
        val told = client.post("/api/details", buildJsonObject { put("Track", uri) }).list("sections").flatMap { it.list("fields") }.filter { it.flag("copy") }.mapNotNull { it.text("value") }
        if (told.any { it.endsWith(".cue", ignoreCase = true) }) throw MusicTrouble(Problem.SongRefused, "This song is a part of a longer file.")
        return told.firstOrNull { value -> PLACES.any(value::startsWith) && !value.endsWith("/") } ?: throw MusicTrouble(Problem.SongRefused, "Rufin doesn't say where this song is.")
    }

    /** Where the watch can get the song by itself; empty when only the phone can. */
    suspend fun link(uri: String, quality: Quality): String = signedIn(uri).let { (server, song) -> server.link(song, quality) }.orEmpty()

    /** A song on its way from the server to [file]. */
    private class Fetch(val song: Pair<String, Quality>, @Volatile var file: File) {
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
        val current = fetching.withLock {
            fetch?.takeIf { it.song == uri to quality && it.state.value.failure == null && it.file.exists() } ?: start(uri, quality).also { fetch = it }
        }
        val end = offset + PART
        val state = withTimeoutOrNull(PATIENCE) { current.state.first { it.size >= end || it.whole || it.failure != null } } ?: current.state.value
        state.failure?.let { throw it }
        val length = (minOf(state.size, end) - offset).coerceAtLeast(0).toInt()
        val bytes = ByteArray(length)
        if (length > 0) withContext(Dispatchers.IO) { RandomAccessFile(current.file, "r").use { it.seek(offset); it.readFully(bytes) } }
        return Reply.Part(bytes, state.whole && offset + length >= state.size, current.copy)
    }

    private suspend fun start(uri: String, quality: Quality): Fetch {
        val (server, song) = signedIn(uri)
        fetch?.job?.cancel()
        // Also what was left when the app was ended in the middle of a song.
        folder.listFiles()?.forEach { it.delete() }
        folder.mkdirs()
        val fetch = Fetch(uri to quality, File.createTempFile("song", null, folder))
        fetch.job = scope.launch(Dispatchers.IO) {
            try {
                server.open(song, quality).use { audio ->
                    // One that is made smaller here is given out only then.
                    val kbps = quality.kbps.takeUnless { audio.fits }
                    fetch.file.outputStream().use { out ->
                        val buffer = ByteArray(65_536)
                        while (true) {
                            val read = runInterruptible { audio.stream.read(buffer) }
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            if (kbps == null) fetch.state.update { it.copy(size = it.size + read) }
                        }
                    }
                    if (kbps != null) {
                        val small = File.createTempFile("small", null, folder)
                        if (phone?.shrink(fetch.file, small, kbps) == true) { fetch.file.delete(); fetch.file = small } else small.delete()
                        fetch.state.update { it.copy(size = fetch.file.length()) }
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

    /** The song's lyrics as its server or file has them, or else as LRCLIB does when Rufin's settings let it ask there. */
    suspend fun lyrics(uri: String): Reply.Lyrics {
        val (server, song) = signedIn(uri)
        server.lyrics(song)?.let { lines -> found(lines, uri, "").takeIf { it.state == LyricsState.Found } }?.let { return it }
        val title = client.post("/api/details", buildJsonObject { put("Track", uri) }).text("title").orEmpty()
        val source = songOf(uri)?.first ?: client.get("/api/sources").list("sources").firstOrNull { MusicKind.of(it.text("kind")) == MusicKind.Local }?.text("id")
        val about = client.get("/api/tracks", "source" to source, "q" to title, "limit" to 100).list("tracks").firstOrNull { it.text("uri") == uri } ?: return Reply.Lyrics(LyricsState.None, uri = uri)
        return lookUp.of(uri, title, about.text("artist").orEmpty(), (about.long("duration_ms") ?: 0) / 1000)
    }

    companion object {
        /** Leaves room for the rest of the message. */
        private const val PART = Wire.MAX_REPLY - 1_000L
        /** Shorter than the watch waits for an answer. */
        private const val PATIENCE = 10_000L

        /** The source and Rufin's id of the song that it calls [uri]; null for one that goes by another address. */
        internal fun songOf(uri: String): Pair<String, String>? {
            if (!uri.startsWith(TRACK)) return null
            val (source, song) = uri.removePrefix(TRACK).split('/').takeIf { it.size == 2 } ?: return null
            fun plain(text: String) = URLDecoder.decode(text.replace("+", "%2B"), "UTF-8")
            return plain(source) to plain(song)
        }
        private const val TRACK = "rufin:source/track/"
        private val LOCAL = listOf("file:", "content:", "rufin:document/")
        private val LOCAL_SIGN_IN = MusicSignIn("", "", "", kind = MusicKind.Local)
        private val PLACES = listOf("/", "http://", "https://", "smb://", "rufin-document://", "content://")
        private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    }
}
