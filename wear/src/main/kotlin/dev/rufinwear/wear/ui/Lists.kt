package dev.rufinwear.wear.ui

import android.app.RemoteInput
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Category
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.FilledIconButton
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ListSubHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import androidx.wear.input.RemoteInputIntentHelper
import dev.rufinwear.protocol.Mode
import dev.rufinwear.protocol.Node
import dev.rufinwear.protocol.Output
import dev.rufinwear.protocol.Playable
import dev.rufinwear.protocol.Playback
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.Row
import dev.rufinwear.wear.RemoteModel
import dev.rufinwear.wear.Saved
import dev.rufinwear.wear.Trouble
import dev.rufinwear.wear.line
import dev.rufinwear.wear.order
import dev.rufinwear.wear.trouble
import kotlinx.coroutines.CancellationException

/** A list screen: the scaffold, the round shape's padding and the scaling at its edges. */
@Composable
fun ListScreen(state: TransformingLazyColumnState = rememberTransformingLazyColumnState(), content: TransformingLazyColumnScope.(TransformationSpec) -> Unit) {
    val spec = rememberTransformationSpec()
    ScreenScaffold(state) { padding ->
        TransformingLazyColumn(state = state, contentPadding = padding) { content(spec) }
    }
}

/** The pages of the library, the ones a wrist needs first at the top. */
private val shelves: List<Triple<Node, String, ImageVector>> = listOf(
    Triple(Node.Home, "Home", Icons.Rounded.Home),
    Triple(Node.Playlists(), "Playlists", Icons.AutoMirrored.Rounded.PlaylistPlay),
    Triple(Node.Favorites, "Favorites", Icons.Rounded.Favorite),
    Triple(Node.Albums, "Albums", Icons.Rounded.Album),
    Triple(Node.Artists, "Artists", Icons.Rounded.Person),
    Triple(Node.Songs, "Songs", Icons.Rounded.MusicNote),
    Triple(Node.Genres, "Genres", Icons.Rounded.Category),
    Triple(Node.SmartPlaylists(), "Smart playlists", Icons.Rounded.AutoAwesome),
    Triple(Node.Radio, "Radio", Icons.Rounded.Radio),
)

@Composable
fun LibraryPage(open: (Node, String) -> Unit, search: (String) -> Unit, saved: () -> Unit, settings: () -> Unit) {
    val ask = rememberTextInput("Search", search)
    ListScreen { spec ->
        item { ListHeader(Modifier.transformedHeight(this, spec)) { Text("Library") } }
        item { ListRow("Search", ask, spec) { Icon(Icons.Rounded.Search, null, Modifier.size(24.dp)) } }
        items(shelves, key = { it.second }) { (node, title, icon) ->
            ListRow(title, { open(node, title) }, spec) { Icon(icon, null, Modifier.size(24.dp)) }
        }
        item { ListRow("On this watch", saved, spec) { Icon(Icons.Rounded.Watch, null, Modifier.size(24.dp)) } }
        // Always here: the player's buttons can be hidden and its swipes changed.
        item { ListRow("Settings", settings, spec) { Icon(Icons.Rounded.Settings, null, Modifier.size(24.dp)) } }
    }
}

/** The watch's own text input: voice, keyboard or handwriting, whichever the person uses. */
@Composable
fun rememberTextInput(label: String, done: (String) -> Unit): () -> Unit {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val text = result.data?.let(RemoteInput::getResultsFromIntent)?.getCharSequence(INPUT)?.toString()?.trim()
        if (!text.isNullOrEmpty()) done(text)
    }
    return remember(launcher, label) {
        {
            val intent: Intent = RemoteInputIntentHelper.createActionRemoteInputIntent()
            RemoteInputIntentHelper.putRemoteInputsExtra(intent, listOf(RemoteInput.Builder(INPUT).setLabel(label).build()))
            try { launcher.launch(intent) } catch (_: ActivityNotFoundException) { /* This watch has no text input. */ }
        }
    }
}

/** The rows of a page, read as they scroll into view. */
class Pages(private val model: RemoteModel, private val node: Node, private val query: String) {
    val list = TransformingLazyColumnState()
    val rows = mutableStateListOf<Row>()
    var more by mutableStateOf(true); private set
    var trouble by mutableStateOf<Trouble?>(null); private set

    /** How many rows were asked for, which can be more than the watch has a way to show. */
    private var asked = 0

    suspend fun load() {
        val before = rows.size
        // A page that brings no row to show would leave nothing to scroll to, and so never be followed by the next.
        do read() while (more && trouble == null && rows.size == before)
    }

    private suspend fun read() {
        if (!more) return
        trouble = null
        try {
            val page = model.ask(Request.Browse(node, asked, PAGE, query)) as Reply.Page
            // A library that changed between two pages can repeat a row, and a list takes each key once.
            val known = rows.mapTo(HashSet()) { it.key }
            rows += page.rows.filter { known.add(it.key) }
            asked += PAGE
            more = page.more
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            trouble = failure.trouble()
        }
    }
}

/** Keeps what a list screen showed while another one is open over it, so the way back leads to the same place. */
class Shelf : ViewModel() {
    private var shown: Pair<Pair<Node, String>, Pages>? = null
    fun pages(model: RemoteModel, node: Node, query: String): Pages =
        shown?.takeIf { it.first == node to query }?.second ?: Pages(model, node, query).also { shown = (node to query) to it }
}

@Composable
fun BrowseScreen(model: RemoteModel, shelf: Shelf, node: Node, title: String, startQuery: String, open: (Node, String) -> Unit, saved: (String) -> Unit, played: () -> Unit) {
    val contents by model.saved.contents.collectAsState()
    var query by rememberSaveable { mutableStateOf(startQuery) }
    var retries by remember { mutableIntStateOf(0) }
    val pages = remember(node, query) { shelf.pages(model, node, query) }
    val list = pages.list
    var chosen by remember { mutableStateOf<Row?>(null) }
    val filter = rememberTextInput(if (node == Node.Search) "Search" else "Filter $title") { query = it }

    LaunchedEffect(pages, retries) {
        if (pages.rows.isEmpty() || pages.trouble != null) pages.load()
        // The next page is on its way before the end shows.
        snapshotFlow { list.layoutInfo.let { (it.visibleItems.lastOrNull()?.index ?: 0) >= it.totalItemsCount - AHEAD } to pages.rows.size }
            .collect { (near, _) -> if (near && pages.more && pages.trouble == null) pages.load() }
    }
    val trouble = pages.trouble
    if (pages.rows.isEmpty() && trouble != null) return ScreenScaffold { TroubleMessage(trouble, model::openOnPhone) { retries++ } }

    fun play(what: Playable, mode: Mode = Mode.Replace, shuffle: Boolean = false) {
        model.play(what, mode, shuffle)
        if (mode == Mode.Replace) played()
    }

    ListScreen(list) { spec ->
        item { ListHeader(Modifier.transformedHeight(this, spec)) {
            Text(if (query.isEmpty()) title else "“$query”", maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        } }
        if (pages.rows.isNotEmpty() && node.playsWhole) item {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                FilledIconButton({ play(Playable.Page(node, query)) }) { Icon(Icons.Rounded.PlayArrow, "Play") }
                FilledTonalIconButton({ play(Playable.Page(node, query), shuffle = true) }) { Icon(Icons.Rounded.Shuffle, "Shuffle") }
                FilledTonalIconButton({ play(Playable.Page(node, query), Mode.Append) }) { Icon(Icons.AutoMirrored.Rounded.QueueMusic, "Add to queue") }
            }
        }
        // The whole of one album or playlist, or the favorites; not a filtered part, nor everything there is.
        if (pages.rows.isNotEmpty() && node.playsWhole && node != Node.Songs && query.isEmpty()) item {
            val whole = Row("", title, "", if (node is Node.Album) pages.rows.first().art else node.art, node, Playable.Page(node))
            val kept = remember(contents) { model.saved.holds(whole) }
            CompactButton({ if (kept) saved(Saved.key(whole)!!) else model.save(whole) }, icon = { Icon(if (kept) Icons.Rounded.DownloadDone else Icons.Rounded.Download, null) }) {
                Text(if (kept) "On this watch" else "Save to watch")
            }
        }
        if (node == Node.Search || (node.filters && (pages.rows.size > FEW || query.isNotEmpty()))) item {
            Row(Modifier.fillMaxWidth(), Arrangement.Center) {
                CompactButton(filter, icon = { Icon(if (node == Node.Search) Icons.Rounded.Search else Icons.Rounded.FilterList, null) }) {
                    Text(if (node == Node.Search) "Search again" else "Filter")
                }
                if (node != Node.Search && query.isNotEmpty()) FilledTonalIconButton({ query = "" }, Modifier.size(32.dp)) { Icon(Icons.Rounded.Close, "Clear filter") }
            }
        }
        if (node is Node.Artist && pages.rows.isNotEmpty()) item {
            ListRow("All songs", { open(Node.ArtistSongs(node.id), title) }, spec) { Icon(Icons.Rounded.MusicNote, null, Modifier.size(24.dp)) }
        }
        var section: String? = null
        pages.rows.toList().forEach { row ->
            if (row.section != null && row.section != section) {
                val heading = row.section!!
                item(key = "section $heading") { ListSubHeader(Modifier.transformedHeight(this, spec)) { Text(heading) } }
            }
            section = row.section
            item(key = row.key) {
                val next = row.open
                ListRow(row.title, { if (next != null) open(next, row.title) else row.play?.let { play(it) } }, spec, row.subtitle,
                    onLongClick = { chosen = row }.takeIf { row.uri != null || (next != null && row.play != null) }, longClickLabel = "Play options") {
                    Cover(model, row.art, row.icon, round = next is Node.Artist)
                }
            }
        }
        if (pages.trouble != null) item { Button({ retries++ }, Modifier.fillMaxWidth()) { Text("Try again") } }
        else if (pages.more) item { CircularProgressIndicator(Modifier.padding(12.dp).size(28.dp)) }
        else if (pages.rows.isEmpty()) item {
            Text(if (query.isEmpty()) "Nothing here yet" else "Nothing found", Modifier.fillMaxWidth().padding(16.dp),
                textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    var elsewhere by remember { mutableStateOf<Row?>(null) }
    chosen?.let { row -> PlayOptions(row, { chosen = null }, ::play, { elsewhere = row }.takeIf { model.now.value.state?.outputs == true },
        if (row.open == null || row.play == null) null else if (model.pins.holds(row)) "Remove from tile" else "Pin to tile", model.saved.holds(row).takeIf { row.uri != null || row.play is Playable.Page }, { model.save(row) }) { model.pin(row) } }
    elsewhere?.let { row -> PlayOn(model, row, { elsewhere = null }, played) }
}

/** Asks where to play [row], among the places the phone can play to. */
@Composable
private fun PlayOn(model: RemoteModel, row: Row, dismiss: () -> Unit, played: () -> Unit) {
    val what = row.play ?: return
    var trouble by remember { mutableStateOf<Trouble?>(null) }
    val outputs by produceState<List<Output>?>(null) {
        value = try { model.outputs() } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            trouble = failure.trouble(); emptyList()
        }
    }
    AlertDialog(true, dismiss, title = { Text("Play on") }, text = trouble?.let { { Text(it.line(), textAlign = TextAlign.Center) } }) {
        val found = outputs
        if (found == null) item { CircularProgressIndicator(Modifier.size(28.dp)) }
        else items(found.size) { index ->
            val output = found[index]
            val pick = { dismiss(); model.playOn(what, output, false); played() }
            if (output.selected) Button(pick, Modifier.fillMaxWidth(), icon = { OutputIcon(output) }) { Text(output.name, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            else FilledTonalButton(pick, Modifier.fillMaxWidth(), icon = { OutputIcon(output) }) { Text(output.name, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        }
    }
}

/** What a long press on a row offers. */
@Composable
private fun PlayOptions(row: Row, dismiss: () -> Unit, play: (Playable, Mode, Boolean) -> Unit, elsewhere: (() -> Unit)?, pin: String?,
    saved: Boolean?, onSave: () -> Unit, onPin: () -> Unit) {
    val what = row.uri?.let(Playable::Track) ?: row.play ?: return
    fun pick(mode: Mode, shuffle: Boolean = false) { dismiss(); play(if (mode == Mode.Replace) row.play ?: what else what, mode, shuffle) }
    AlertDialog(true, dismiss, title = { Text(row.title, maxLines = 2, overflow = TextOverflow.Ellipsis) }) {
        item { Button({ pick(Mode.Replace) }, Modifier.fillMaxWidth()) { Text("Play") } }
        if (row.open != null) item { FilledTonalButton({ pick(Mode.Replace, true) }, Modifier.fillMaxWidth()) { Text("Shuffle") } }
        item { FilledTonalButton({ pick(Mode.Next) }, Modifier.fillMaxWidth()) { Text("Play next") } }
        item { FilledTonalButton({ pick(Mode.Append) }, Modifier.fillMaxWidth()) { Text("Add to queue") } }
        if (elsewhere != null && row.play != null) item { FilledTonalButton({ dismiss(); elsewhere() }, Modifier.fillMaxWidth()) { Text("Play on…") } }
        if (saved != null) item { FilledTonalButton({ dismiss(); onSave() }, Modifier.fillMaxWidth()) { Text(if (saved) "Remove from watch" else "Save to watch") } }
        if (pin != null) item { FilledTonalButton({ dismiss(); onPin() }, Modifier.fillMaxWidth()) { Text(pin) } }
    }
}

@Composable
fun QueueScreen(model: RemoteModel, playing: Playback?, close: () -> Unit) {
    var trouble by remember { mutableStateOf<Trouble?>(null) }
    var retries by remember { mutableIntStateOf(0) }
    val list = rememberTransformingLazyColumnState()
    var placed by remember { mutableStateOf(false) }
    // Read when opened; from then on the model reads it again as the queue changes.
    LaunchedEffect(retries) {
        try { model.readQueue(); trouble = null } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            trouble = failure.trouble()
        }
    }
    // What was read before shows at once, unless the queue has been changed since: a tap would play another song.
    // A list on the screen stays until the new one is there.
    var shown by remember { mutableStateOf(model.queued?.takeIf { it.order == playing?.order }?.rows) }
    val queued = model.queued
    LaunchedEffect(queued) { if (queued != null && queued.order == playing?.order) shown = queued.rows }
    val queue = shown
    if (queue == null) return ScreenScaffold { trouble?.let { TroubleMessage(it, model::openOnPhone) { retries++ } } ?: Busy() }
    // The phone's state knows the track that plays before the queue is read again.
    val current = playing?.queuePosition ?: queue.current
    LaunchedEffect(queue) {
        // It opens at the track that plays, and stays where the person scrolled to after that.
        val row = current?.minus(queue.first) ?: return@LaunchedEffect
        if (placed || row !in queue.rows.indices) return@LaunchedEffect
        if (row > 1) list.scrollToItem(row + 1)
        placed = true
    }
    ListScreen(list) { spec ->
        item { ListHeader(Modifier.transformedHeight(this, spec)) { Text(if (queue.total == 0) "Queue is empty" else "Queue · ${queue.total}") } }
        itemsIndexed(queue.rows, key = { _, row -> row.key }) { index, row ->
            val position = queue.first + index
            ListRow(row.title, { model.jump(position); close() }, spec, row.subtitle, selected = position == current) {
                Cover(model, row.art, Icons.Rounded.MusicNote)
            }
        }
    }
}

private val Row.icon: ImageVector get() = when (open) {
    is Node.Album -> Icons.Rounded.Album
    is Node.Artist -> Icons.Rounded.Person
    is Node.Genre -> Icons.Rounded.Category
    is Node.Playlist -> Icons.AutoMirrored.Rounded.PlaylistPlay
    is Node.SmartPlaylist -> Icons.Rounded.AutoAwesome
    is Node.Playlists, is Node.SmartPlaylists -> Icons.Rounded.Folder
    else -> when (play) {
        is Playable.Mix -> Icons.Rounded.Shuffle
        is Playable.Station -> Icons.Rounded.Radio
        else -> Icons.Rounded.MusicNote
    }
}

private val Node.playsWhole get() = when (this) {
    is Node.Album, is Node.Artist, is Node.ArtistSongs, is Node.Genre, is Node.Playlist, is Node.SmartPlaylist, Node.Songs, Node.Favorites -> true
    else -> false
}

/** The cover of a page, as the row that led to it has it. */
private val Node.art get() = when (this) {
    is Node.Playlist -> "l:$id"
    is Node.SmartPlaylist -> "m:$id"
    is Node.Genre -> "g:$id"
    else -> null
}

private val Node.filters get() = this != Node.Home && this != Node.Radio && this !is Node.Album

private const val INPUT = "text"
private const val PAGE = 25
private const val AHEAD = 8
private const val FEW = 9
