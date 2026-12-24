package dev.rufinwear.relay

import dev.rufinwear.protocol.Node
import dev.rufinwear.protocol.Output
import dev.rufinwear.protocol.Peer
import dev.rufinwear.protocol.Playable
import dev.rufinwear.protocol.Playback
import dev.rufinwear.protocol.Repeat
import dev.rufinwear.protocol.Row
import dev.rufinwear.protocol.Status
import kotlinx.serialization.json.JsonObject

// Rufin's answers as the watch gets them. A row of Rufin's is about 2 KB, mostly links for its web page; over
// Bluetooth only what the watch shows is worth sending.

/** Keys of covers: a media address, a picture Rufin named, or a playlist, smart playlist or genre by its number. */
internal fun artUri(uri: String?) = uri?.takeIf { it.isNotEmpty() }?.let { "u:$it" }
internal fun artPicture(picture: String?) = picture?.takeIf { it.isNotEmpty() }?.let { "p:$it" }

internal fun playback(json: JsonObject): Playback {
    val current = json.obj("current")
    val track = current?.obj("track")
    return Playback(
        // Rufin says "buffering" or "loading" while it is on its way to playing.
        status = when (json.text("state")) {
            "stopped", null -> Status.Stopped
            "paused" -> Status.Paused
            else -> Status.Playing
        },
        loading = json.text("state") in setOf("resolving", "buffering", "loading"),
        title = track?.text("title").orEmpty(),
        artist = track?.text("artist").orEmpty(),
        album = track?.text("album").orEmpty(),
        uri = track?.text("uri"),
        art = artPicture(current?.text("picture")) ?: artUri(track?.text("uri")),
        positionMs = json.long("position_ms") ?: 0,
        durationMs = json.long("duration_ms") ?: 0,
        volume = if (current?.flag("fixed_volume") == true) null else json.number("volume")?.toFloat(),
        shuffle = json.flag("shuffle"),
        repeat = when (json.text("repeat")) { "all" -> Repeat.All; "one" -> Repeat.One; else -> Repeat.Off },
        autoDj = json.flag("auto_dj"),
        favorite = track?.flag("favorite") == true,
        live = current?.flag("live") == true,
        canSeek = json.flag("can_seek"),
        sleeping = json.value("sleep_timer") != null,
        queuePosition = current?.long("position")?.toInt(),
        queueTotal = json.long("queue_total")?.toInt() ?: 0,
        queueRevision = json.long("queue_revision") ?: 0,
    )
}

internal fun peers(json: JsonObject): List<Peer> {
    val sessions = json.list("sessions").associateBy { it.text("device") }
    return json.list("devices").filter { it.flag("enrolled") }.mapNotNull { device ->
        val id = device.text("id") ?: return@mapNotNull null
        val session = sessions[id]
        val track = session?.obj("track")
        Peer(
            id = id,
            name = device.text("name").orEmpty(),
            reachable = device.flag("reachable"),
            playing = session?.flag("playing") == true,
            title = session?.text("title").orEmpty(),
            artist = track?.obj("metadata")?.text("artist").orEmpty(),
            art = artUri(track?.text("media_uri")),
            uri = track?.text("media_uri"),
            durationMs = track?.obj("metadata")?.long("duration_millis") ?: 0,
        )
    }
}

internal fun outputs(json: JsonObject): List<Output> = json.list("outputs")
    // A browser is an output only for the page open in it.
    .filter { it.text("kind") != "stream" || it.flag("selected") }
    .map {
        Output(it.text("kind").orEmpty(), it.text("id"), it.text("title") ?: it.text("name").orEmpty(), it.text("protocol"), it.flag("selected"))
    }

private fun tracks(count: Long?) = when (count) { null -> ""; 1L -> "1 track"; else -> "$count tracks" }

/** The row of a track in the list [page], from which it plays on; alone when it stands in no page. */
internal fun trackRow(json: JsonObject, index: Int, page: Node?, query: String = "", section: String? = null): Row {
    val uri = json.text("uri").orEmpty()
    val entry = json.long("id").takeIf { page is Node.Playlist }
    return Row(
        key = "t$index:$uri",
        title = json.text("title").orEmpty(),
        subtitle = json.text("artist").orEmpty(),
        art = artUri(uri),
        play = if (page == null) Playable.Track(uri) else Playable.Page(page, query, anchor = uri.takeIf { entry == null }, entry = entry),
        section = section,
        favorite = json.flag("favorite"),
        uri = uri,
    )
}

/** Any row of the library by its kind; null for a kind the watch has no page for. */
internal fun row(json: JsonObject, index: Int, page: Node?, query: String = "", section: String? = null): Row? {
    val id = json.long("id")
    val title = json.text("title") ?: json.text("name").orEmpty()
    val count = tracks(json.long("track_count"))
    fun opens(node: Node, subtitle: String, art: String?) =
        Row("${json.text("kind")}$id${section.orEmpty()}", title, subtitle, art, node, Playable.Page(node), section, json.flag("favorite"))
    val uri = artUri(json.text("uri"))
    if (json.text("kind") == "track") return trackRow(json, index, page, query, section)
    if (id == null) return null
    return when (json.text("kind")) {
        "album" -> opens(Node.Album(id), json.text("artist").orEmpty(), uri)
        "artist" -> opens(Node.Artist(id), count, uri)
        "genre" -> opens(Node.Genre(id), count, "g:$id")
        "playlist" -> opens(Node.Playlist(id), count, "l:$id")
        "smart-playlist" -> opens(Node.SmartPlaylist(id), "", "m:$id")
        "playlist-folder" -> opens(if (json.flag("smart")) Node.SmartPlaylists(id) else Node.Playlists(id), "Folder", null).copy(play = null)
        else -> null
    }
}

internal fun stationRow(json: JsonObject, section: String?): Row {
    val key = json.long("key")
    val listed = json.text("listed")
    return Row("s${key ?: listed}", json.text("name").orEmpty(), json.text("description").orEmpty(),
        artPicture(json.text("picture")), play = Playable.Station(key, listed), section = section)
}
