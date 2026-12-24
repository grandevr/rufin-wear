package dev.rufinwear.wear

import android.content.Context
import android.util.AtomicFile
import dev.rufinwear.protocol.Playable
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Row
import dev.rufinwear.protocol.Wire
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A song kept on the watch, or on its way there while [bytes] is zero. */
@Serializable
data class SavedSong(val uri: String, val title: String, val artist: String = "", val art: String? = null, val bytes: Long = 0, val refused: Boolean = false) {
    val here get() = bytes > 0
}

/** An album, a playlist or the like that was saved. The songs that were saved one by one are the list [Saved.SINGLES]. */
@Serializable
data class SavedList(val key: String, val title: String, val subtitle: String = "", val art: String? = null, val what: Playable? = null,
    val songs: List<String> = emptyList(), /** Whether [songs] still have to be asked for. */ val unread: Boolean = false)

@Serializable
data class Contents(val lists: List<SavedList> = emptyList(), val songs: Map<String, SavedSong> = emptyMap()) {
    fun songsOf(list: SavedList) = list.songs.mapNotNull(songs::get)
    val bytes get() = songs.values.sumOf { it.bytes }
    /** What is left to do, a list to read before a song to get. */
    val unread get() = lists.firstOrNull { it.unread }
    val missing get() = songs.values.filter { !it.here && !it.refused }
    val busy get() = unread != null || missing.isNotEmpty()
}

/** What is saved on this watch to be played without the phone: the songs with their covers and lyrics. */
class Saved(context: Context, /** Reads what there is; without it, that is read before anything else happens. */ reader: CoroutineScope? = null) {
    private val folder = File(context.filesDir, "saved")
    private val index = AtomicFile(File(folder, "index.json"))
    private val json = Json { ignoreUnknownKeys = true }
    private val now = MutableStateFlow(Contents())
    private val read = CompletableDeferred<Unit>()
    /** Empty until it is [ready]. */
    val contents: StateFlow<Contents> = now.asStateFlow()

    init {
        fun start() { try { now.value = read() } finally { read.complete(Unit) } }
        if (reader == null) start() else reader.launch { start() }
    }

    /** Waits until what is saved is known. */
    suspend fun ready() = read.await()

    private fun read(): Contents = runCatching { json.decodeFromString<Contents>(index.readFully().decodeToString()) }.getOrDefault(Contents())

    @Synchronized
    private fun change(change: (Contents) -> Contents) {
        // A moment at most, and only right after the app started.
        if (!read.isCompleted) runBlocking { read.await() }
        val before = now.value
        val changed = change(before)
        // A song stays as long as one list has it.
        val kept = changed.lists.flatMapTo(HashSet()) { it.songs }
        val after = changed.copy(songs = changed.songs.filterKeys { it in kept })
        if (after == before) return
        folder.mkdirs()
        val out = index.startWrite()
        try { out.write(json.encodeToString(after).encodeToByteArray()); index.finishWrite(out) } catch (failure: Throwable) { index.failWrite(out); throw failure }
        now.value = after
        (before.songs.keys - after.songs.keys).forEach { uri -> listOf(audio(uri), lyricsFile(uri)).forEach(File::delete) }
        (before.covers() - after.covers()).forEach { coverFile(it).delete() }
    }

    private fun Contents.covers() = (lists.mapNotNull { it.art } + songs.values.mapNotNull { it.art }).toSet()

    fun holds(row: Row): Boolean = key(row).let { key -> if (key == null) row.uri in now.value.lists.firstOrNull { it.key == SINGLES }?.songs.orEmpty() else now.value.lists.any { it.key == key } }

    /** Notes [row] down to be saved: a page of songs as a list, and a song among the single ones. */
    fun add(row: Row) = change { contents ->
        val key = key(row)
        if (key != null) return@change if (contents.lists.any { it.key == key }) contents
            else contents.copy(lists = listOf(SavedList(key, row.title, row.subtitle, row.art, row.play, unread = true)) + contents.lists)
        val uri = row.uri ?: return@change contents
        val singles = contents.lists.firstOrNull { it.key == SINGLES } ?: SavedList(SINGLES, "Songs")
        val songs = contents.songs + (uri to (contents.songs[uri]?.copy(refused = false) ?: SavedSong(uri, row.title, row.subtitle, row.art)))
        contents.copy(lists = contents.lists.filter { it.key != SINGLES } + singles.copy(songs = (singles.songs + uri).distinct()), songs = songs)
    }

    fun remove(row: Row) { key(row)?.let(::remove) ?: row.uri?.let(::removeSingle) }
    fun remove(key: String) = change { it.copy(lists = it.lists.filter { list -> list.key != key }) }
    fun removeSingle(uri: String) = change { contents ->
        contents.copy(lists = contents.lists.mapNotNull { if (it.key == SINGLES) it.copy(songs = it.songs - uri).takeIf { left -> left.songs.isNotEmpty() } else it })
    }

    /** Has the songs of a list asked for again, and those tried again that the server refused. */
    fun renew(key: String) = change { contents ->
        val list = contents.lists.firstOrNull { it.key == key } ?: return@change contents
        val songs = contents.songs.mapValues { (uri, song) -> if (uri in list.songs) song.copy(refused = false) else song }
        contents.copy(lists = contents.lists.map { if (it.key == key && it.what != null) it.copy(unread = true) else it }, songs = songs)
    }

    /** The songs a list has by now; the ones that are here stay here. */
    fun fill(key: String, rows: List<Row>) = change { contents ->
        val found = rows.filter { it.uri != null }.associateBy { it.uri!! }
        contents.copy(lists = contents.lists.map { if (it.key == key) it.copy(songs = found.keys.toList(), unread = false) else it },
            songs = contents.songs + found.mapValues { (uri, row) -> contents.songs[uri] ?: SavedSong(uri, row.title, row.subtitle, row.art) })
    }

    /** Takes [file] in as the audio of [uri]. */
    @Synchronized
    fun keep(uri: String, file: File) {
        val size = file.length()
        // Removed while it was on its way.
        if (uri !in now.value.songs) { file.delete(); return }
        audio(uri).parentFile!!.mkdirs()
        check(file.renameTo(audio(uri))) { "The song could not be stored" }
        change { it.copy(songs = it.songs + (uri to it.songs.getValue(uri).copy(bytes = size))) }
    }

    fun refuse(uri: String) = change { contents -> contents.songs[uri]?.let { contents.copy(songs = contents.songs + (uri to it.copy(refused = true))) } ?: contents }

    /** Where a song is put together until it is whole. */
    fun draft(uri: String) = File(folder, "drafts/${code(uri)}").apply { parentFile!!.mkdirs() }
    fun clearDrafts() { File(folder, "drafts").deleteRecursively() }

    fun audio(uri: String) = File(folder, "audio/${code(uri)}")
    fun coverFile(art: String) = File(folder, "covers/${code(art)}")
    private fun lyricsFile(uri: String) = File(folder, "lyrics/${code(uri)}")

    fun cover(art: String): ByteArray? = coverFile(art).takeIf { it.exists() }?.let { file ->
        // It may be taken off the watch at this very moment.
        try { file.readBytes() } catch (_: IOException) { null }
    }
    fun hasCover(art: String) = coverFile(art).exists()
    fun keepCover(art: String, image: ByteArray) = coverFile(art).apply { parentFile!!.mkdirs() }.writeBytes(image)

    fun lyrics(uri: String): Reply.Lyrics? = lyricsFile(uri).takeIf { it.exists() }?.let { runCatching { Wire.reply(it.readBytes()) as Reply.Lyrics }.getOrNull() }
    fun hasLyrics(uri: String) = lyricsFile(uri).exists()
    fun keepLyrics(uri: String, lyrics: Reply.Lyrics) = lyricsFile(uri).apply { parentFile!!.mkdirs() }.writeBytes(Wire.encode(lyrics))

    /** The room left for songs, with some kept free for the watch itself. */
    val room get() = (folder.apply { mkdirs() }.usableSpace - RESERVE).coerceAtLeast(0)

    companion object {
        const val SINGLES = "songs"
        private const val RESERVE = 300_000_000L

        /** What makes a list the same one again; null for a single song. */
        fun key(row: Row): String? = (row.play as? Playable.Page)?.takeIf { row.uri == null }?.let { code(Json.encodeToString<Playable>(it)) }
        private fun code(text: String) = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).take(16).joinToString("") { "%02x".format(it) }
    }
}
