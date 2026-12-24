package dev.rufinwear.wear.ui

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Category
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.FilledIconButton
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.transformedHeight
import dev.rufinwear.protocol.Node
import dev.rufinwear.protocol.Playable
import dev.rufinwear.wear.Contents
import dev.rufinwear.wear.RemoteModel
import dev.rufinwear.wear.Saved
import dev.rufinwear.wear.SavedList
import dev.rufinwear.wear.Trouble
import dev.rufinwear.wear.told

/** What is saved on the watch, with how the saving goes. */
@Composable
fun SavedScreen(model: RemoteModel, open: (String) -> Unit) {
    val contents by model.saved.contents.collectAsState()
    val saving by model.saving.collectAsState()
    val context = LocalContext.current
    ListScreen { spec ->
        item { ListHeader(Modifier.transformedHeight(this, spec)) { Text("On this watch") } }
        if (contents.lists.isEmpty()) {
            item { Note("Hold an album, a playlist or a song in the library and choose Save to watch. Then it plays here without your phone.") }
            return@ListScreen
        }
        val now = saving
        val left = contents.missing.size
        if (contents.busy) item {
            val trouble = now?.trouble
            when {
                now?.full == true -> ListRow("The watch is full", { model.saveAgain() }, spec, "Remove something, then tap") { Icon(Icons.Rounded.Warning, null, Modifier.size(24.dp)) }
                trouble != null -> {
                    val told = trouble.told()
                    ListRow(told.title, { if (told.onPhone) model.openOnPhone(); model.saveAgain() }, spec, if (told.onPhone) "Tap to open on phone" else if (trouble == Trouble.NoPhone) "Goes on when it's near" else "Tap to try again") {
                        Icon(Icons.Rounded.Warning, null, Modifier.size(24.dp))
                    }
                }
                now == null -> ListRow("Waiting to save", { model.saveAgain() }, spec, songs(left)) { Icon(Icons.Rounded.Sync, null, Modifier.size(24.dp)) }
                else -> ListRow(now.title, {}, spec, if (left == 0) "Saving" else "Saving · $left to go") {
                    val share = now.share
                    if (share == null) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
                    else CircularProgressIndicator({ share }, Modifier.size(24.dp), strokeWidth = 3.dp)
                }
            }
        }
        contents.lists.forEach { list ->
            item(key = list.key) { ListRow(list.title, { open(list.key) }, spec, contents.about(list)) { Cover(model, list.art, list.icon) } }
        }
        item { Note("${Formatter.formatShortFileSize(context, contents.bytes)} used, ${Formatter.formatShortFileSize(context, model.saved.room)} left") }
    }
}

/** One album or playlist on the watch. */
@Composable
fun SavedListScreen(model: RemoteModel, key: String, close: () -> Unit, played: () -> Unit) {
    val contents by model.saved.contents.collectAsState()
    val list = contents.lists.firstOrNull { it.key == key } ?: return ScreenScaffold { Busy() }
    val songs = contents.songsOf(list)
    val ready = songs.any { it.here }
    var removing by remember { mutableStateOf(false) }
    var single by remember { mutableStateOf<dev.rufinwear.wear.SavedSong?>(null) }
    ListScreen { spec ->
        item { ListHeader(Modifier.transformedHeight(this, spec)) { Text(list.title, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center) } }
        item {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                FilledIconButton({ model.playHere(songs); played() }, enabled = ready) { Icon(Icons.Rounded.PlayArrow, "Play") }
                FilledTonalIconButton({ model.playHere(songs, shuffle = true); played() }, enabled = ready) { Icon(Icons.Rounded.Shuffle, "Shuffle") }
                FilledTonalIconButton({ removing = true }) { Icon(Icons.Rounded.DeleteOutline, "Remove from watch") }
            }
        }
        if (list.unread || songs.any { !it.here }) item { Note(contents.about(list)) }
        songs.forEachIndexed { index, song ->
            item(key = "$index ${song.uri}") {
                ListRow(song.title, { model.playHere(songs, song); played() }, spec, if (song.refused) "Couldn't be saved" else song.artist, enabled = song.here,
                    onLongClick = { single = song }.takeIf { list.key == Saved.SINGLES }, longClickLabel = "Remove") { Cover(model, song.art, Icons.Rounded.MusicNote) }
            }
        }
        if (!list.unread && (list.what != null || songs.any { it.refused })) item {
            ListRow("Check for changes", { model.saveAgain(key) }, spec, "Adds and removes songs") { Icon(Icons.Rounded.Sync, null, Modifier.size(24.dp)) }
        }
    }
    val song = single
    if (removing || song != null) {
        fun dismiss() { removing = false; single = null }
        AlertDialog(true, ::dismiss, title = { Text("Remove from watch?") }, text = { Text(song?.title ?: list.title, textAlign = TextAlign.Center) },
            confirmButton = { AlertDialogDefaults.ConfirmButton({
                dismiss()
                if (song != null) model.saved.removeSingle(song.uri) else model.saved.remove(key)
                if (model.saved.contents.value.lists.none { it.key == key }) close()
            }) },
            dismissButton = { AlertDialogDefaults.DismissButton(::dismiss) })
    }
}

private fun songs(count: Int) = if (count == 1) "1 song" else "$count songs"

private fun Contents.about(list: SavedList): String {
    val songs = songsOf(list)
    val here = songs.count { it.here }
    return if (list.unread && songs.isEmpty()) "Waiting" else if (here < songs.size) "$here of ${songs(songs.size)}" else songs(here)
}

private val SavedList.icon: ImageVector get() = when ((what as? Playable.Page)?.node) {
    is Node.Album -> Icons.Rounded.Album
    is Node.Artist, is Node.ArtistSongs -> Icons.Rounded.Person
    is Node.Genre -> Icons.Rounded.Category
    is Node.Playlist, is Node.SmartPlaylist -> Icons.AutoMirrored.Rounded.PlaylistPlay
    Node.Favorites -> Icons.Rounded.Favorite
    else -> Icons.Rounded.MusicNote
}
