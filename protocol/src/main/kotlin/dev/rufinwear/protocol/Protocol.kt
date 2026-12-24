@file:OptIn(ExperimentalSerializationApi::class)

package dev.rufinwear.protocol

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.cbor.ByteString
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray

/** What the watch and the phone say to each other: one request, one reply, over the Data Layer. */
object Wire {
    const val PATH = "/rufin/rpc"

    /** The capability the phone app declares in `res/values/wear.xml`. */
    const val PHONE_CAPABILITY = "rufin_relay"

    /** The capability the watch app declares. */
    const val WATCH_CAPABILITY = "rufin_remote"

    /** A Data Layer message holds 100 KB; replies stay under this. */
    const val MAX_REPLY = 90_000

    /** What a phone app says to a request it doesn't know. Those from before 0.8.2 say it in the same words. */
    const val OUTDATED = "Update Rufin Wear on the phone and on the watch"

    private val cbor = Cbor { ignoreUnknownKeys = true; encodeDefaults = false }

    /** The first version of the watch app that reads packed replies. */
    const val PACKS_FROM = 15

    /** What a packed reply starts with, which no plain one does. */
    private const val PACKED: Byte = 0

    fun encode(request: Request): ByteArray = cbor.encodeToByteArray(request)
    fun encode(reply: Reply): ByteArray = cbor.encodeToByteArray(reply)
    fun request(bytes: ByteArray): Request = cbor.decodeFromByteArray(bytes)
    fun reply(bytes: ByteArray): Reply = cbor.decodeFromByteArray(if (bytes.firstOrNull() == PACKED) unpack(bytes) else bytes)

    /** Lists repeat themselves a lot, and come over Bluetooth in a tenth of their size when packed. Pictures and songs are packed already. */
    fun pack(reply: Reply): ByteArray {
        val plain = encode(reply)
        if (plain.size < WORTH_PACKING || reply is Reply.Image || reply is Reply.Images || reply is Reply.Part) return plain
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        val packed = ByteArrayOutputStream(plain.size / 4).apply {
            write(PACKED.toInt())
            DeflaterOutputStream(this, deflater).use { it.write(plain) }
        }.toByteArray()
        deflater.end()
        return if (packed.size < plain.size) packed else plain
    }

    private fun unpack(bytes: ByteArray): ByteArray {
        val inflater = Inflater(true)
        try {
            return InflaterInputStream(ByteArrayInputStream(bytes, 1, bytes.size - 1), inflater).use { it.readBytes() }
        } catch (broken: IOException) {
            throw SerializationException("A packed reply is broken", broken)
        } finally { inflater.end() }
    }

    private const val WORTH_PACKING = 300
}

@Serializable
sealed interface Request {
    /** The state, once it differs from [since] or [waitMs] passed. [version] is the watch app's. */
    @Serializable data class Watch(val since: Long = 0, val waitMs: Long = 0, val version: Int = 0) : Request

    /** Does [command] on the paired device [peer], or on the phone without one. */
    @Serializable data class Do(val command: Command, val peer: String? = null) : Request

    @Serializable data class Browse(val node: Node, val offset: Int = 0, val limit: Int = 30, val query: String = "") : Request
    @Serializable data class Play(val what: Playable, val mode: Mode = Mode.Replace, val shuffle: Boolean = false) : Request
    /** The [limit] tracks around the one that plays. */
    @Serializable data class Queue(val limit: Int = 100) : Request
    @Serializable data class Art(val key: String, val size: Int) : Request

    /** Several covers in one go. Answers [Reply.Images]. */
    @Serializable data class Arts(val keys: List<String>, val size: Int) : Request

    /** Adds the track [uri] to the playlist [playlist], unless it is in there. Answers [Reply.Added]. */
    @Serializable data class AddToPlaylist(val playlist: Long, val uri: String) : Request

    /** Puts the phone in charge of what [peer] plays: the queue comes to the phone, and the sound stays there. */
    @Serializable data class TakeOver(val peer: String) : Request

    /** Brings the queue of [peer] to the phone, which pauses that device. */
    @Serializable data class ContinueHere(val peer: String) : Request

    /** Where the phone's music can play. Answers [Reply.Outputs]. */
    @Serializable data object Outputs : Request
    @Serializable data class SetOutput(val output: Output) : Request

    /** Plays [what] on [output], with the phone in charge. The phone's music stays on that output until it is changed. */
    @Serializable data class PlayOn(val what: Playable, val output: Output, val shuffle: Boolean = false) : Request

    /** The lyrics of what plays on the paired device [peer], or on the phone without one. Answers [Reply.Lyrics]. */
    @Serializable data class Lyrics(val peer: String? = null) : Request

    /** Where the music server has the song [uri], for a watch that can reach it itself. Answers [Reply.Link]. */
    @Serializable data class SongLink(val uri: String, val quality: Quality) : Request

    /** The song [uri] from the byte [offset] on, which the phone gets from the music server. Answers [Reply.Part]. */
    @Serializable data class SongPart(val uri: String, val quality: Quality, val offset: Long) : Request

    /** The lyrics of any song [uri] of the music server. Answers [Reply.Lyrics]. */
    @Serializable data class SongLyrics(val uri: String) : Request
}

/** How the songs kept on the watch sound, against the room they take. */
@Serializable enum class Quality(val kbps: Int?) { Small(96), Standard(160), Original(null) }

@Serializable enum class Mode { Replace, Next, Append }
@Serializable enum class Repeat { Off, All, One }
@Serializable enum class Status { Stopped, Playing, Paused }

@Serializable
sealed interface Command {
    @Serializable data object PlayPause : Command
    @Serializable data object Next : Command
    @Serializable data object Previous : Command
    @Serializable data class SeekBy(val ms: Long) : Command
    @Serializable data class SeekTo(val ms: Long) : Command
    @Serializable data class Volume(val value: Float) : Command
    @Serializable data class Shuffle(val on: Boolean) : Command
    @Serializable data class SetRepeat(val mode: Repeat) : Command
    @Serializable data class AutoDj(val on: Boolean) : Command
    @Serializable data class Favorite(val uri: String, val on: Boolean) : Command
    @Serializable data class Jump(val position: Int) : Command

    /** Takes the track [uri] out of the queue. It has to be at [position] still, or nothing happens. */
    @Serializable data class QueueRemove(val position: Int, val uri: String) : Command

    /** Puts the track [uri], which has to be at [position] still, in front of the one at [before], or last without it. */
    @Serializable data class QueueMove(val position: Int, val uri: String, val before: Int?) : Command

    /** Pauses after [minutes]; zero turns the timer off. */
    @Serializable data class Sleep(val minutes: Int) : Command
}

/** A page of the library. */
@Serializable
sealed interface Node {
    @Serializable data object Home : Node
    @Serializable data class Playlists(val folder: Long? = null) : Node
    @Serializable data class SmartPlaylists(val folder: Long? = null) : Node
    @Serializable data object Albums : Node
    @Serializable data object Artists : Node
    @Serializable data object Songs : Node
    @Serializable data object Favorites : Node
    @Serializable data object Genres : Node
    @Serializable data object Radio : Node
    @Serializable data class Album(val id: Long) : Node
    @Serializable data class Artist(val id: Long) : Node
    @Serializable data class ArtistSongs(val id: Long) : Node
    @Serializable data class Genre(val id: Long) : Node
    @Serializable data class Playlist(val id: Long) : Node
    @Serializable data class SmartPlaylist(val id: Long) : Node

    /** What was played last, as Rufin's Home lists it; empty when Rufin's Home doesn't show that. */
    @Serializable data object Recent : Node

    /** The playlists that take the track [uri]. */
    @Serializable data class AddTo(val uri: String) : Node

    /** What a search finds; the text is [Request.Browse.query]. */
    @Serializable data object Search : Node
}

/** Something that plays. */
@Serializable
sealed interface Playable {
    /** A whole page in its own order, starting at the track [anchor] or the playlist entry [entry]. */
    @Serializable data class Page(val node: Node, val query: String = "", val anchor: String? = null, val entry: Long? = null) : Playable
    @Serializable data class Track(val uri: String) : Playable
    @Serializable data class Mix(val entry: Int) : Playable
    @Serializable data class Station(val key: Long? = null, val listed: String? = null) : Playable
}

/** A row opens [open] when it has one, and otherwise plays [play]. */
@Serializable
data class Row(
    val key: String,
    val title: String,
    val subtitle: String = "",
    val art: String? = null,
    val open: Node? = null,
    val play: Playable? = null,
    val section: String? = null,
    val favorite: Boolean = false,
    /** The track itself, for Play next and Add to queue. */
    val uri: String? = null,
)

@Serializable
data class Playback(
    val status: Status = Status.Stopped,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val uri: String? = null,
    val art: String? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    /** From 0 to 1; null when the output's volume can't be changed. */
    val volume: Float? = null,
    val shuffle: Boolean = false,
    val repeat: Repeat = Repeat.Off,
    val autoDj: Boolean = false,
    val favorite: Boolean = false,
    val live: Boolean = false,
    val canSeek: Boolean = false,
    val sleeping: Boolean = false,
    val queuePosition: Int? = null,
    val queueTotal: Int = 0,
    /** Another one whenever the queue holds other tracks or another order. */
    val queueRevision: Long = 0,
    /** The receiver the phone casts to, by name. */
    val castingTo: String? = null,
    /** On its way to playing: the song isn't heard yet, and its position stands still. */
    val loading: Boolean = false,
)

/** Another device of the Rufin Connect profile and what it plays or last played. */
@Serializable
data class Peer(
    val id: String,
    val name: String,
    val reachable: Boolean,
    val playing: Boolean = false,
    val title: String = "",
    val artist: String = "",
    val art: String? = null,
    val uri: String? = null,
    val durationMs: Long = 0,
) {
    val hasSession get() = title.isNotEmpty()
}

@Serializable
data class State(
    val revision: Long,
    val playback: Playback = Playback(),
    val phoneName: String = "",
    val connectOn: Boolean = false,
    val peers: List<Peer> = emptyList(),
    /** Whether this Rufin lets a remote choose the output; releases up to 0.22 do not. */
    val outputs: Boolean = false,
)

@Serializable
data class Output(val kind: String, val id: String? = null, val name: String, val protocol: String? = null, val selected: Boolean = false)

/** A line of lyrics, with the moment it starts when the lyrics are timed. */
@Serializable
data class LyricLine(
    val text: String,
    val startMs: Long? = null,
    /** The line in pieces that are sung one after another, when Rufin has word timings and is set to show them. */
    val words: List<LyricWord> = emptyList(),
    /** How the line is pronounced, in Latin letters. */
    val reading: String = "",
    val translation: String = "",
)

@Serializable data class LyricWord(val text: String, val startMs: Long)

@Serializable enum class LyricsState { Found, None, Instrumental, Loading }

@Serializable
enum class Problem {
    /** The phone app has not been approved in Rufin yet, or was removed there. */
    NotApproved,

    /** Nothing answers: Rufin is closed or its Controller is off. */
    NotRunning,
    NotInstalled,
    NoSource,
    Failed,

    /** The phone app isn't signed in to the server that has this song. */
    NoMusicServer,

    /** The music server doesn't answer the phone. */
    MusicServerAway,

    /** The music server doesn't have this song, or won't hand it over. */
    SongRefused,
}

@Serializable
sealed interface Reply {
    /**
     * [state] with its position as of the moment this was sent. [heldMs] is how long the phone kept the question, which
     * tells the watch how long the messages took; older phones don't say. A [rough] position may trail by half a second.
     */
    @Serializable data class Current(val state: State, val heldMs: Long? = null, val rough: Boolean = false) : Reply
    @Serializable data class Page(val rows: List<Row>, val more: Boolean) : Reply
    @Serializable data class QueueRows(val rows: List<Row>, val first: Int, val current: Int?, val total: Int) : Reply
    @Serializable class Image(@ByteString val bytes: ByteArray) : Reply

    /**
     * The covers a [Request.Arts] asked for: one after another in [bytes], each as long as [sizes] says. Songs of one
     * album share theirs, so [of] tells for each key which cover it has, or that it has [NONE], or is [LATER].
     */
    @Serializable class Images(@ByteString val bytes: ByteArray, val sizes: List<Int>, val of: List<Int>) : Reply {
        fun image(index: Int): ByteArray = sizes.take(index).sum().let { bytes.copyOfRange(it, it + sizes[index]) }

        companion object {
            const val NONE = -1
            /** It isn't here yet or had no room, and is to be asked for again. */
            const val LATER = -2
        }
    }
    @Serializable data class Outputs(val outputs: List<Output>) : Reply
    @Serializable data object Done : Reply
    @Serializable data class Link(val url: String) : Reply

    /**
     * A piece of a song. An empty one that isn't the [last] means the server is still at it. Only pieces of one [copy] fit
     * together: a server that converts a song never makes quite the same file twice.
     */
    @Serializable class Part(@ByteString val bytes: ByteArray, val last: Boolean, val copy: Long) : Reply

    /** [count] is 0 when the playlist had the track already. */
    @Serializable data class Added(val count: Int) : Reply

    /** [uri] is the track the lyrics belong to, and [credit] says who gave them. */
    @Serializable data class Lyrics(val state: LyricsState, val lines: List<LyricLine> = emptyList(), val uri: String? = null, val credit: String = "") : Reply
    @Serializable data class Failed(val problem: Problem, val message: String = "") : Reply
}
