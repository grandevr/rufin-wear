package dev.rufinwear.relay

import dev.rufinwear.protocol.Command
import dev.rufinwear.protocol.Mode
import dev.rufinwear.protocol.Node
import dev.rufinwear.protocol.Output
import dev.rufinwear.protocol.Playable
import dev.rufinwear.protocol.Problem
import dev.rufinwear.protocol.Repeat
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.Row
import dev.rufinwear.protocol.Wire
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** The phone's own volume, which is what Rufin on Android plays through while it doesn't cast. */
interface PhoneVolume {
    val level: StateFlow<Float>
    fun set(level: Float)
}

/** What the relay needs of the device it runs on. */
interface Host {
    /** Null where Rufin's volume is the one that counts, as on a desktop. */
    val volume: PhoneVolume?
    val rufinInstalled: Boolean

    /** Starts Rufin when it is not running, and keeps it until [release]. */
    fun wake()
    fun release()

    /** Makes a cover [size] pixels wide at most and small enough for one message; null when it can't be read. */
    fun shrink(image: ByteArray, size: Int): ByteArray?
}

/** Answers the watch's requests from Rufin's API. */
class Relay(private val client: RufinClient, private val host: Host, private val scope: CoroutineScope, private val music: MusicServer? = null) {
    private val lyrics = Lyrics(client)
    private val tracker = StateTracker(client, host, scope)
    private val peers = Mutex()
    private val queueEdits = Mutex()
    @Volatile private var recentReadAt: Long? = null
    private val seek = PeerSeek(client, tracker) { peer, command, millis ->
        control(peer, buildJsonObject { put("command", command); millis?.let { put("millis", it) } })
    }

    suspend fun handle(request: Request): Reply = try {
        // Most songs for the watch come from a music server, so Rufin can sleep.
        if (request !is Request.SongPart && (request !is Request.SongLink || music?.needsRufin(request.uri) == true)) tracker.keep(open = request is Request.Watch && request.waitMs >= LONG_WAIT)
        when (request) {
            is Request.Watch -> tracker.next(request.since, request.waitMs)
            // One after another there: two quick taps on play would otherwise both see it paused.
            is Request.Do -> done { if (request.peer == null) { onPhone(request.command); tracker.expectNews() } else peers.withLock { onPeer(request.peer!!, request.command) } }
            is Request.Browse -> browse(request)
            is Request.Play -> done { play(request); tracker.expectNews() }
            is Request.Queue -> queue(request.limit)
            is Request.Art -> Reply.Image(cover(request.key, request.size).await().getOrThrow())
            is Request.Arts -> arts(request)
            is Request.AddToPlaylist -> Reply.Added(client.post("/api/playlists/entries", buildJsonObject {
                put("id", request.playlist); putJsonArray("uris") { add(request.uri) }; put("skip_duplicates", true)
            }).long("added")?.toInt() ?: 0)
            is Request.ContinueHere -> done { peers.withLock {
                client.post("/api/queue/history/restore", buildJsonObject { put("kind", "device"); put("peer", request.peer) })
            } }
            is Request.TakeOver -> done { peers.withLock { takeOver(request.peer) } }
            Request.Outputs -> Reply.Outputs(outputs(client.get("/api/outputs", "discover" to true)))
            is Request.SetOutput -> done { client.post("/api/outputs", choice(request.output)); tracker.outputChanged() }
            is Request.PlayOn -> done { peers.withLock { playOn(request) } }
            is Request.Lyrics -> request.peer?.let { lyrics.there(it) } ?: lyrics.here()
            is Request.SongLink -> Reply.Link(server().link(request.uri, request.quality))
            is Request.SongPart -> server().part(request.uri, request.quality, request.offset)
            is Request.SongLyrics -> server().lyrics(request.uri)
        }
    } catch (failure: Throwable) {
        failure.rethrowCancellation()
        failed(failure, host)
    }

    private fun server() = music ?: throw MusicTrouble(Problem.NoMusicServer)

    fun close() = tracker.stop()

    fun releaseIfIdle() = tracker.releaseIfIdle()

    private suspend fun done(action: suspend () -> Unit): Reply { action(); return Reply.Done }

    private suspend fun onPhone(command: Command) {
        when (command) {
            Command.PlayPause -> playback("play-pause")
            Command.Next -> playback("next")
            Command.Previous -> playback("previous")
            is Command.SeekBy -> playback("seek") { put("offset_ms", command.ms) }
            is Command.SeekTo -> playback("seek") { put("position_ms", command.ms) }
            is Command.Volume -> {
                val level = command.value.coerceIn(0f, 1f)
                val phone = host.volume
                if (phone != null && !tracker.casting) phone.set(level)
                else playback("volume") { put("volume", level); put("persist", true) }
            }
            is Command.Shuffle -> playback("shuffle") { put("enabled", command.on) }
            is Command.SetRepeat -> playback("repeat") { put("mode", command.mode.wire) }
            is Command.AutoDj -> playback("auto-dj") { put("enabled", command.on) }
            is Command.Favorite -> client.post("/api/favorite", buildJsonObject {
                put("kind", "track"); put("uri", command.uri); put("favorite", command.on)
            })
            is Command.Jump -> client.post("/api/queue/activate", buildJsonObject { put("position", command.position) })
            is Command.QueueRemove -> editQueue(command.position, command.uri) {
                client.post("/api/queue/item", buildJsonObject { put("position", command.position) })
            }
            is Command.QueueMove -> editQueue(command.position, command.uri) {
                client.post("/api/queue/reorder", buildJsonObject {
                    putJsonArray("positions") { add(command.position) }; put("before", command.before)
                })
            }
            is Command.Sleep -> playback("sleep-timer") {
                if (command.minutes <= 0) put("action", "off")
                else { put("action", "start"); put("kind", "minutes"); put("value", command.minutes); put("finish_track", false) }
            }
        }
    }

    /**
     * Rufin takes a place in the queue, and the queue may have changed since the watch read it: [edit] runs only while
     * [uri] is still there. It ends once the queue has changed, so the next one finds it as this one left it.
     */
    private suspend fun editQueue(position: Int, uri: String, edit: suspend () -> Unit) = queueEdits.withLock {
        val there = client.get("/api/queue", "limit" to QUEUE_ROWS).list("window").firstOrNull { it.long("position")?.toInt() == position }
        if (there?.obj("track")?.text("uri") != uri) throw Refused(409, "The queue has changed. Try again.")
        val before = tracker.queueRevision
        edit()
        tracker.awaitQueue(before)
    }

    private suspend fun playback(action: String, body: JsonObjectBuilder.() -> Unit = {}) =
        client.post("/api/playback/$action", buildJsonObject(body))

    /** Rufin Connect carries these to the other device; it takes no favorite or sleep timer. */
    private suspend fun onPeer(peer: String, command: Command) {
        if (command is Command.SeekBy) return seek.by(peer, command.ms)
        seek.forget()
        if (command == Command.PlayPause) {
            // Not a toggle: that would do the opposite of what the watch shows when Rufin is behind.
            val play = !tracker.plays(peer, client.get("/api/connect"))
            control(peer, buildJsonObject { put("command", if (play) "play" else "pause") })
            return tracker.tell(peer, play, client.get("/api/connect"))
        }
        control(peer, buildJsonObject {
            when (command) {
                Command.Next -> put("command", "next")
                Command.Previous -> put("command", "previous")
                is Command.Volume -> { put("command", "volume"); put("value", command.value.coerceIn(0f, 1f)) }
                is Command.Shuffle -> { put("command", "shuffle"); put("enabled", command.on) }
                is Command.AutoDj -> { put("command", "auto_dj"); put("enabled", command.on) }
                is Command.SeekTo -> { put("command", "seek"); put("millis", command.ms) }
                else -> throw IllegalArgumentException("Another device can't do that from here")
            }
        })
    }

    private suspend fun control(peer: String, command: JsonObject) {
        client.post("/api/connect", buildJsonObject {
            put("action", "control"); put("peer", peer); put("command", command)
        })
    }

    private suspend fun takeOver(peer: String) {
        val output = outputs(client.get("/api/outputs", "discover" to true)).firstOrNull { it.id == peer }
            ?: throw IllegalStateException("That device can't play for your phone. Update Rufin on it.")
        val playing = tracker.plays(peer, client.get("/api/connect"))
        client.post("/api/queue/history/restore", buildJsonObject { put("kind", "device"); put("peer", peer) })
        try {
            // It starts here at once, and is not to be heard here.
            playback("pause")
            client.post("/api/outputs", choice(output))
        } catch (failure: Throwable) {
            // That device still has its queue.
            if (playing) withContext(NonCancellable) { control(peer, buildJsonObject { put("command", "play") }) }
            throw failure
        }
        if (playing) playback("play")
        tracker.outputChanged()
    }

    /** Moves the phone's sound first, so the music starts there and is not heard here. */
    private suspend fun playOn(request: Request.PlayOn) {
        val playing = tracker.playing
        if (playing) playback("pause")
        try {
            client.post("/api/outputs", choice(request.output))
        } catch (failure: Throwable) {
            if (playing) withContext(NonCancellable) { playback("play") }
            throw failure
        }
        tracker.outputChanged()
        play(Request.Play(request.what, shuffle = request.shuffle))
    }

    private suspend fun browse(request: Request.Browse): Reply {
        val node = request.node
        val q = request.query.takeIf { it.isNotBlank() }
        // One more than asked for says whether there are more.
        val limit = request.limit.coerceIn(1, 60)
        val window = arrayOf<Pair<String, Any?>>("offset" to request.offset, "limit" to limit + 1, "q" to q)
        suspend fun page(path: String, list: String, vararg extra: Pair<String, Any?>): Reply {
            val rows = client.get(path, *window, *extra).list(list)
            return Reply.Page(rows.take(limit).mapIndexedNotNull { index, json ->
                row(json, request.offset + index, node, request.query)
            }, rows.size > limit)
        }
        return when (node) {
            Node.Home -> home()
            is Node.Playlists -> page("/api/playlists", "playlists", "playlist_folder" to node.folder)
            is Node.SmartPlaylists -> page("/api/smart-playlists", "smart_playlists", "playlist_folder" to node.folder)
            Node.Albums -> page("/api/albums", "albums")
            Node.Artists -> page("/api/artists", "artists", "album_artists" to true)
            Node.Songs -> page("/api/tracks", "tracks")
            Node.Favorites -> page("/api/tracks", "tracks", "favorites" to true)
            Node.Genres -> page("/api/genres", "genres")
            Node.Radio -> radio()
            is Node.Album -> page("/api/albums/tracks", "tracks", "id" to node.id)
            is Node.Artist -> page("/api/artists/albums", "albums", "id" to node.id, "album_artists" to true)
            is Node.ArtistSongs -> page("/api/artists/tracks", "tracks", "id" to node.id, "album_artists" to true)
            is Node.Genre -> page("/api/genres/tracks", "tracks", "id" to node.id)
            is Node.Playlist -> page("/api/playlists/entries", "entries", "id" to node.id)
            is Node.SmartPlaylist -> page("/api/smart-playlists/tracks", "tracks", "id" to node.id)
            Node.Recent -> recent(limit)
            is Node.AddTo -> {
                val found = client.get("/api/playlists/destinations", *window, "source" to source(node.uri)).list("playlists")
                Reply.Page(found.take(limit).mapNotNull { json ->
                    val id = json.long("id") ?: return@mapNotNull null
                    Row("p$id", json.text("name").orEmpty(), art = "l:$id", open = Node.Playlist(id))
                }, found.size > limit)
            }
            Node.Search -> search(request.query)
        }
    }

    private suspend fun home(): Reply = Reply.Page(client.get("/api/home").list("sections").flatMap { section ->
        val title = section.text("title").orEmpty()
        val tiles = section.list("tiles").mapNotNull { tile ->
            val entry = tile.long("entry")?.toInt() ?: return@mapNotNull null
            Row("m$entry", tile.text("title").orEmpty(), play = Playable.Mix(entry), section = title)
        }
        // The Showcase repeats albums the other sections or the library have; on a watch it only pushes them down.
        val items = if (section.text("block") == "Showcase") emptyList() else section.list("items").take(HOME_ROWS)
        tiles + items.mapIndexedNotNull { index, json -> row(json, index, null, section = title) }
    }.unique(), false)

    private suspend fun recent(limit: Int): Reply {
        // A server keeps this list, and Rufin asks for it only now and then. The last one does when the server is away.
        val now = System.nanoTime() / 1_000_000
        if (recentReadAt.let { it == null || now - it > RECENT_AGE }) try {
            withTimeoutOrNull(RECENT_PATIENCE) {
                client.post("/api/home", buildJsonObject { put("source", selectedSource()); put("block", RECENT) })
                recentReadAt = now
            }
        } catch (_: Refused) { }
        val section = client.get("/api/home", "block" to RECENT).list("sections").firstOrNull { it.text("block") == RECENT }
        return Reply.Page(section?.list("items").orEmpty().take(limit).mapIndexedNotNull { index, json -> row(json, index, null) }, false)
    }

    private suspend fun selectedSource() = client.get("/api/sources").text("selected") ?: throw Refused(400, "No source selected")

    /** Where the track [uri] is from: a server's playlists take only its own tracks. */
    private suspend fun source(uri: String): String {
        val here = client.get("/api/playback").obj("current")?.obj("track")?.takeIf { it.text("uri") == uri }
        val track = here ?: client.get("/api/connect").list("sessions").firstNotNullOfOrNull { session -> session.obj("track")?.takeIf { it.text("media_uri") == uri } }
        return track?.text("source_id") ?: selectedSource()
    }

    private suspend fun radio(): Reply {
        val page = client.get("/api/stations")
        return Reply.Page((page.list("stations").map { stationRow(it, "Your stations") } +
            page.list("suggested").map { stationRow(it, "Suggested") }).take(60), false)
    }

    private suspend fun search(query: String): Reply {
        if (query.isBlank()) return Reply.Page(emptyList(), false)
        val found = client.get("/api/search", "q" to query)
        // Rufin after 0.22 answers sections; 0.22 answers one list of each kind.
        val sections = found.list("sections").map { section ->
            section.text("title").orEmpty() to (section.list("rows") to section.list("stations"))
        }.ifEmpty {
            listOf("Songs" to "tracks", "Albums" to "albums", "Artists" to "artists").map { (title, list) -> title to (found.list(list) to emptyList()) }
        }
        return Reply.Page(sections.flatMap { (title, found) ->
            val (rows, stations) = found
            rows.take(SEARCH_ROWS).mapIndexedNotNull { index, json -> row(json, index, null, section = title) } +
                stations.take(SEARCH_ROWS).map { stationRow(it, title) }
        }.unique(), false)
    }

    /** A list needs each row's key once. */
    private fun List<Row>.unique() = distinctBy { it.section to it.key }.map { it.copy(key = "${it.section}/${it.key}") }

    private suspend fun play(request: Request.Play) {
        val mode = request.mode.name.lowercase()
        // Rufin has no "play this shuffled": a collection plays in the order the shuffle setting says.
        if (request.shuffle) onPhone(Command.Shuffle(true))
        when (val what = request.what) {
            is Playable.Track -> client.post("/api/queue", buildJsonObject {
                putJsonArray("uris") { add(what.uri) }; put("mode", mode)
            })
            is Playable.Mix -> {
                // This route alone takes no request without its source.
                val played = client.post("/api/home/quick-mix", buildJsonObject { put("source", selectedSource()); put("entry", what.entry) })
                if (played.value("played") != null && !played.flag("played")) throw Refused(404, "Nothing matches this mix")
            }
            is Playable.Station -> client.post("/api/queue/station", buildJsonObject {
                if (what.key != null) put("key", what.key) else put("listed", what.listed)
            })
            is Playable.Page -> client.post("/api/queue/${what.node.queueRoute}", buildJsonObject {
                what.node.id?.let { put("id", it) }
                if (what.node is Node.Artist || what.node is Node.ArtistSongs) put("album_artists", true)
                if (what.node == Node.Favorites) put("favorites", true)
                if (what.query.isNotBlank()) put("q", what.query)
                what.anchor?.let { put("anchor_uri", it) }
                what.entry?.let { put("anchor_entry", it) }
                put("mode", mode)
            })
        }
    }

    private suspend fun queue(limit: Int): Reply {
        val queue = client.get("/api/queue", "limit" to limit.coerceIn(1, QUEUE_ROWS))
        val first = queue.list("window").firstOrNull()?.long("position")?.toInt() ?: 0
        // A row's place in the list is its place in the queue, so none is left out.
        val rows = queue.list("window").mapIndexed { index, item ->
            val track = item.obj("track")
            Row("q${first + index}", track?.text("title").orEmpty(), track?.text("artist").orEmpty(), artUri(track?.text("uri")), uri = track?.text("uri"))
        }
        return Reply.QueueRows(rows, first, queue.long("current_index")?.toInt(), queue.long("total")?.toInt() ?: rows.size)
    }

    private class Cover(val image: Deferred<Result<ByteArray>>, val at: Long)

    /** Covers on their way, and those of the last moments, which the watch may still ask for. */
    private val covers = object : LinkedHashMap<String, Cover>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Cover>) = size > COVERS
    }

    /** The cover [key], empty when there is none. It goes on coming when the one who asked no longer waits. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun cover(key: String, size: Int): Deferred<Result<ByteArray>> = synchronized(covers) {
        val now = System.nanoTime() / 1_000_000
        // One that failed or is missing may be there the next time.
        covers["$size $key"]?.takeIf { now - it.at < COVER_AGE && !(it.image.isCompleted && (it.image.isCancelled || it.image.getCompleted().getOrNull()?.isNotEmpty() != true)) }?.let { return it.image }
        scope.async { runCatching { art(key, size.coerceIn(24, 480)) }.onFailure { it.rethrowCancellation() } }.also {
            covers.remove("$size $key")
            covers["$size $key"] = Cover(it, now)
        }
    }

    /** What is there of several covers. A slow one doesn't hold the others up: the watch asks for it again. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun arts(request: Request.Arts): Reply {
        val asked = request.keys.map { cover(it, request.size) }
        if (asked.isEmpty()) return Reply.Images(ByteArray(0), emptyList(), emptyList())
        withTimeoutOrNull(COVER_PATIENCE) {
            select { asked.forEach { it.onJoin {} } }
            withTimeoutOrNull(TOGETHER) { asked.joinAll() }
        }
        val here = asked.map { if (it.isCompleted && !it.isCancelled) it.getCompleted() else null }
        if (here.all { it != null && it.isFailure }) throw here.first()!!.exceptionOrNull()!!
        val images = LinkedHashMap<ByteBuffer, Int>()
        var room = COVERS_ROOM
        val of = here.map { result ->
            val image = result?.getOrNull()
            when {
                image == null -> Reply.Images.LATER
                image.isEmpty() -> Reply.Images.NONE
                else -> images[ByteBuffer.wrap(image)] ?: if (images.isNotEmpty() && image.size > room) Reply.Images.LATER
                    else { room -= image.size; images.size.also { images[ByteBuffer.wrap(image)] = it } }
            }
        }
        val bytes = ByteArrayOutputStream().apply { images.keys.forEach { write(it.array()) } }.toByteArray()
        return Reply.Images(bytes, images.keys.map { it.array().size }, of)
    }

    private suspend fun art(key: String, size: Int): ByteArray {
        val value = key.drop(2)
        val name = when (key.take(2)) { "p:" -> "picture"; "l:" -> "playlist"; "m:" -> "smart_playlist"; "g:" -> "genre"; else -> "uri" }
        val image = client.bytes("/api/artwork", name to value, "size" to size)
            ?.let { if (it.size <= SMALL) it else host.shrink(it, size)?.takeIf { small -> small.size < it.size } ?: it }
        return if (image == null || image.size > Wire.MAX_REPLY) ByteArray(0) else image
    }

    private fun choice(output: Output): JsonObject = buildJsonObject {
        put("kind", output.kind)
        output.id?.let { put("id", it) }
        if (output.kind == "remote") { put("name", output.name); put("protocol", output.protocol) }
    }

    private companion object {
        /** A watch that waits this long for news is one whose app is open. */
        const val LONG_WAIT = 4_000L

        /** A cover up to this size is sent as Rufin gave it. */
        const val SMALL = 8_000
        const val COVERS = 60
        const val COVER_AGE = 60_000L
        const val COVER_PATIENCE = 10_000L
        /** How long the first covers wait for the others, so that they come together. */
        const val TOGETHER = 200L
        /** Bluetooth takes a moment for more, and the first ones should show soon. */
        const val COVERS_ROOM = 45_000
        const val HOME_ROWS = 6
        const val SEARCH_ROWS = 8

        /** The most of the queue Rufin gives at once. */
        const val QUEUE_ROWS = 100
        const val RECENT = "RecentlyPlayed"
        const val RECENT_AGE = 60_000L
        const val RECENT_PATIENCE = 4_000L
    }
}

internal val Repeat.wire get() = name.lowercase()

private val Node.queueRoute get() = when (this) {
    is Node.Album -> "album"
    is Node.Artist, is Node.ArtistSongs -> "artist"
    is Node.Genre -> "genre"
    is Node.Playlist -> "playlist"
    is Node.SmartPlaylist -> "smart-playlist"
    Node.Songs, Node.Favorites -> "source"
    else -> throw IllegalArgumentException("This page does not play")
}

private val Node.id get() = when (this) {
    is Node.Album -> id
    is Node.Artist -> id
    is Node.ArtistSongs -> id
    is Node.Genre -> id
    is Node.Playlist -> id
    is Node.SmartPlaylist -> id
    else -> null
}

internal fun failed(failure: Throwable, host: Host): Reply.Failed = when (failure) {
    is NotSignedIn -> Reply.Failed(Problem.NotApproved)
    is MusicTrouble -> Reply.Failed(failure.problem, failure.message.orEmpty())
    is Unreachable -> Reply.Failed(if (host.rufinInstalled) Problem.NotRunning else Problem.NotInstalled)
    else -> failure.message.orEmpty().let {
        Reply.Failed(if (it.contains("No source selected", ignoreCase = true)) Problem.NoSource else Problem.Failed, it)
    }
}
