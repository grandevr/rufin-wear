package dev.rufinwear.wear.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FastRewind
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.Lyrics
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconToggleButton
import androidx.wear.compose.material3.IconToggleButtonDefaults
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ListSubHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import dev.rufinwear.protocol.Output
import dev.rufinwear.protocol.Peer
import dev.rufinwear.protocol.Playback
import dev.rufinwear.protocol.Quality
import dev.rufinwear.protocol.Repeat
import dev.rufinwear.wear.Remote
import dev.rufinwear.wear.Button
import dev.rufinwear.wear.RemoteModel
import dev.rufinwear.wear.Settings
import dev.rufinwear.wear.Swipe
import dev.rufinwear.wear.time
import kotlinx.coroutines.CancellationException

/** The phone, the devices paired to it with Rufin Connect, and, where Rufin offers it, where the phone's sound goes. */
@Composable
fun DevicesScreen(model: RemoteModel, remote: Remote, saved: () -> Unit, close: () -> Unit) {
    val contents by model.saved.contents.collectAsState()
    val state = remote.state
    var offline by remember { mutableStateOf<Peer?>(null) }
    val outputs by produceState(emptyList<Output>(), state?.outputs) {
        if (state?.outputs == true) value = try { model.outputs() } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            emptyList()
        }
    }
    ListScreen { spec ->
        item { ListHeader(Modifier.transformedHeight(this, spec)) { Text("Control") } }
        item {
            val here = state?.playback
            ListRow(state?.phoneName?.ifEmpty { null } ?: "Phone", { model.control(null); close() }, spec,
                here?.title?.ifEmpty { null } ?: "Nothing playing", selected = remote.target == null) { Icon(Icons.Rounded.PhoneAndroid, null, Modifier.size(24.dp)) }
        }
        if (remote.own != null || contents.lists.isNotEmpty()) item {
            // Nothing to control before something was picked.
            ListRow("This watch", { if (remote.own == null) saved() else { model.control(Remote.WATCH); close() } }, spec,
                remote.own?.title?.ifEmpty { null } ?: "Saved music", selected = remote.onWatch) { Icon(Icons.Rounded.Watch, null, Modifier.size(24.dp)) }
        }
        state?.peers.orEmpty().forEach { peer ->
            item(key = peer.id) {
                ListRow(peer.name, { if (peer.reachable) { model.control(peer.id); close() } else offline = peer }, spec,
                    when {
                        !peer.reachable -> if (peer.hasSession) "Offline · ${peer.title}" else "Offline"
                        peer.hasSession -> peer.title
                        else -> "Nothing playing"
                    }, selected = remote.target == peer.id, enabled = peer.reachable || peer.hasSession) {
                    Icon(Icons.Rounded.Computer, null, Modifier.size(24.dp))
                }
            }
        }
        if (state?.connectOn == false) item { Note("Turn on Rufin Connect in Rufin to control your other devices from here.") }
        else if (state?.peers?.isEmpty() == true) item { Note("Pair another device in Rufin Connect and it shows up here.") }
        if (outputs.size > 1) {
            item { ListSubHeader(Modifier.transformedHeight(this, spec)) { Text("Phone plays on") } }
            outputs.forEach { output ->
                item(key = "output ${output.kind} ${output.id}") {
                    ListRow(output.name, { model.choose(output); model.control(null); close() }, spec, selected = output.selected) {
                        OutputIcon(output)
                    }
                }
            }
        }
    }
    offline?.let { peer ->
        AlertDialog(true, { offline = null }, title = { Text("${peer.name} is offline") }, text = { Text("Continue its queue on your phone?", textAlign = TextAlign.Center) },
            confirmButton = { AlertDialogDefaults.ConfirmButton({ offline = null; model.continueHere(peer.id); close() }) },
            dismissButton = { AlertDialogDefaults.DismissButton({ offline = null }) })
    }
}

@Composable
internal fun OutputIcon(output: Output) = Icon(if (output.kind == "local") Icons.Rounded.PhoneAndroid else Icons.Rounded.Cast, null, Modifier.size(24.dp))

@Composable
internal fun Note(text: String) = Text(text, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)

/** Everything the player has no room for. */
@Composable
fun MoreScreen(model: RemoteModel, remote: Remote, queue: () -> Unit, lyrics: () -> Unit, devices: () -> Unit, settings: () -> Unit, addTo: (String) -> Unit, close: () -> Unit) {
    val playback = remote.playback
    val peer = remote.peer
    val song = remote.song?.uri.takeIf { !playback.live }
    ListScreen { spec ->
        item { ListHeader(Modifier.transformedHeight(this, spec)) { Text(peer?.name ?: if (remote.onWatch) "This watch" else "Playback") } }
        // Buttons for the volume, for a watch without a crown.
        item {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
                FilledTonalIconButton({ model.turnVolume(-0.1f) }) { Icon(Icons.AutoMirrored.Rounded.VolumeDown, "Quieter") }
                Text(playback.volume?.let { "${Math.round(it * 100)}%" } ?: "–", style = MaterialTheme.typography.titleMedium)
                FilledTonalIconButton({ model.turnVolume(0.1f) }) { Icon(Icons.AutoMirrored.Rounded.VolumeUp, "Louder") }
            }
        }
        if (peer != null) {
            if (remote.state?.outputs == true) item {
                ListRow("Take over", { model.takeOver(peer); close() }, spec, "Full controls", enabled = peer.reachable && peer.hasSession) {
                    Icon(Icons.Rounded.Cast, null, Modifier.size(24.dp))
                }
            }
            item { ListRow("Continue on phone", { model.continueHere(peer.id) }, spec, "Pauses ${peer.name}") { Icon(Icons.Rounded.PhoneAndroid, null, Modifier.size(24.dp)) } }
            item { ListRow("Add to playlist", { song?.let(addTo) }, spec, enabled = song != null) { Icon(Icons.AutoMirrored.Rounded.PlaylistAdd, null, Modifier.size(24.dp)) } }
            item { ListRow("Lyrics", lyrics, spec) { Icon(Icons.Rounded.Lyrics, null, Modifier.size(24.dp)) } }
            item { ListRow("Devices", devices, spec) { Icon(Icons.Rounded.Devices, null, Modifier.size(24.dp)) } }
            // Rufin Connect tells what a device plays, not its volume, order or queue.
            item { Note("${peer.name} doesn't report its volume. It starts low when you change it here.") }
            item { ListRow("Settings", settings, spec) { Icon(Icons.Rounded.Settings, null, Modifier.size(24.dp)) } }
            return@ListScreen
        }
        item {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)) {
                if (!remote.onWatch) FavoriteToggle(model, playback)
                ShuffleToggle(model, playback)
                RepeatToggle(model, playback)
            }
        }
        if (playback.canSeek) item {
            val position by rememberPosition(model, remote)
            val seconds = model.settings.skipSeconds
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
                FilledTonalIconButton({ model.seekBy(-seconds * 1_000L) }) { Icon(Icons.Rounded.FastRewind, "Back $seconds seconds") }
                Text("${time(position)}\n${time(playback.durationMs)}", style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
                FilledTonalIconButton({ model.seekBy(seconds * 1_000L) }) { Icon(Icons.Rounded.FastForward, "Forward $seconds seconds") }
            }
        }
        item { ListRow("Add to playlist", { song?.let(addTo) }, spec, enabled = song != null) { Icon(Icons.AutoMirrored.Rounded.PlaylistAdd, null, Modifier.size(24.dp)) } }
        item { ListRow("Lyrics", lyrics, spec) { Icon(Icons.Rounded.Lyrics, null, Modifier.size(24.dp)) } }
        item { ListRow("Queue", queue, spec, if (playback.queueTotal == 0) "" else "${(playback.queuePosition ?: 0) + 1} of ${playback.queueTotal}") { Icon(Icons.AutoMirrored.Rounded.QueueMusic, null, Modifier.size(24.dp)) } }
        if (!remote.onWatch) item { ListRow("Auto DJ", { model.autoDj(!playback.autoDj) }, spec, if (playback.autoDj) "On" else "Off", selected = playback.autoDj) { Icon(Icons.Rounded.AutoAwesome, null, Modifier.size(24.dp)) } }
        item { ListRow("Devices", devices, spec) { Icon(Icons.Rounded.Devices, null, Modifier.size(24.dp)) } }
        item {
            ListRow("Sleep timer", { model.sleep(if (playback.sleeping) 0 else 30) }, spec, if (playback.sleeping) "On · tap to turn off" else "Pause in 30 minutes",
                selected = playback.sleeping) { Icon(Icons.Rounded.Bedtime, null, Modifier.size(24.dp)) }
        }
        item { ListRow("Settings", settings, spec) { Icon(Icons.Rounded.Settings, null, Modifier.size(24.dp)) } }
    }
}

@Composable
fun SettingsScreen(settings: Settings) = ListScreen { spec ->
    item { ListHeader(Modifier.transformedHeight(this, spec)) { Text("Settings") } }
    item { ListSubHeader(Modifier.transformedHeight(this, spec)) { Text("Swipes on the player") } }
    item { SwipeRow("Swipe up", settings.swipeUp, spec) { settings.swipeUp = it } }
    item { SwipeRow("Swipe right", settings.swipeRight, spec) { settings.swipeRight = it } }
    item { SwipeRow("Swipe down", settings.swipeDown, spec) { settings.swipeDown = it } }
    item { Note("Tap one to change it. Swiping left always opens the library.") }
    item { ListSubHeader(Modifier.transformedHeight(this, spec)) { Text("Buttons on the player") } }
    item { ButtonRow(settings, Button.Devices, "Devices", Icons.Rounded.Devices, spec) }
    item { ButtonRow(settings, Button.Lyrics, "Lyrics", Icons.Rounded.Lyrics, spec) }
    item { ButtonRow(settings, Button.Volume, "Volume", Icons.AutoMirrored.Rounded.VolumeUp, spec) }
    item { ButtonRow(settings, Button.Queue, "Queue", Icons.AutoMirrored.Rounded.QueueMusic, spec) }
    item { ButtonRow(settings, Button.Favorite, "Favorite", Icons.Rounded.FavoriteBorder, spec) }
    item { ButtonRow(settings, Button.Shuffle, "Shuffle", Icons.Rounded.Shuffle, spec) }
    item { ButtonRow(settings, Button.Repeat, "Repeat", Icons.Rounded.Repeat, spec) }
    item { ButtonRow(settings, Button.Menu, "Playback menu", Icons.Rounded.MoreHoriz, spec) }
    item { ButtonRow(settings, Button.Continue, "Continue on phone", Icons.Rounded.PhoneAndroid, spec) }
    item { Note("What is off here is still in the playback menu. Favorite, shuffle and repeat aren't there for your other devices.") }
    item { ListSubHeader(Modifier.transformedHeight(this, spec)) { Text("While lyrics play") } }
    item {
        ListRow("Keep screen on", { settings.lyricsAwake = !settings.lyricsAwake }, spec, if (settings.lyricsAwake) "On" else "Off", selected = settings.lyricsAwake) {
            Icon(Icons.Rounded.LightMode, null, Modifier.size(24.dp))
        }
    }
    item { ListSubHeader(Modifier.transformedHeight(this, spec)) { Text("Music saved to the watch") } }
    item {
        val quality = settings.quality
        ListRow(quality.name, { settings.quality = Quality.entries[(quality.ordinal + 1) % Quality.entries.size] }, spec, when (quality) {
            Quality.Small -> "About 0.7 MB a minute"
            Quality.Standard -> "About 1.2 MB a minute"
            Quality.Original -> "Files as on your server"
        }) { Icon(Icons.Rounded.HighQuality, null, Modifier.size(24.dp)) }
    }
    item { Note("Counts for songs you save from now on.") }
    item { ListSubHeader(Modifier.transformedHeight(this, spec)) { Text("Hold next or previous") } }
    item {
        val seconds = settings.skipSeconds
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
            val less = Settings.SKIPS.lastOrNull { it < seconds }
            val more = Settings.SKIPS.firstOrNull { it > seconds }
            FilledTonalIconButton({ less?.let { settings.skipSeconds = it } }, enabled = less != null) { Icon(Icons.Rounded.Remove, "Shorter") }
            Text("$seconds s", Modifier.widthIn(min = 52.dp), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            FilledTonalIconButton({ more?.let { settings.skipSeconds = it } }, enabled = more != null) { Icon(Icons.Rounded.Add, "Longer") }
        }
    }
    item {
        val context = LocalContext.current
        val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
        Note("Rufin Wear $version")
    }
}

@Composable
private fun TransformingLazyColumnItemScope.ButtonRow(settings: Settings, button: Button, title: String, icon: ImageVector, spec: TransformationSpec) {
    val shown = settings.shows(button)
    // The menu's button can't be turned off while nothing else opens the menu.
    val needed = button == Button.Menu && settings.menuNeeded
    ListRow(title, { if (!needed) settings.show(button, !shown) }, spec, if (needed) "On · no swipe opens it" else if (shown) "On" else "Off", selected = shown) {
        Icon(icon, null, Modifier.size(24.dp))
    }
}

/** What one swipe opens; a tap moves on to the next choice. */
@Composable
private fun TransformingLazyColumnItemScope.SwipeRow(title: String, chosen: Swipe, spec: TransformationSpec, choose: (Swipe) -> Unit) {
    val (name, icon) = when (chosen) {
        Swipe.Queue -> "Queue" to Icons.AutoMirrored.Rounded.QueueMusic
        Swipe.Lyrics -> "Lyrics" to Icons.Rounded.Lyrics
        Swipe.Menu -> "Playback menu" to Icons.Rounded.MoreHoriz
        Swipe.Devices -> "Devices" to Icons.Rounded.Devices
    }
    ListRow(title, { choose(Swipe.entries[(chosen.ordinal + 1) % Swipe.entries.size]) }, spec, name) { Icon(icon, null, Modifier.size(24.dp)) }
}

/** How a toggle looks: in the menu as Wear draws it, on the player as plain as the buttons beside it until it is on. */
class ToggleLook(val modifier: Modifier, val glyph: Dp)

@Composable
internal fun FavoriteToggle(model: RemoteModel, playback: Playback, look: ToggleLook? = null) =
    Toggle(playback.favorite, if (playback.favorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder, "Favorite", look, playback.uri != null && !playback.live) { model.favorite() }

@Composable
internal fun ShuffleToggle(model: RemoteModel, playback: Playback, look: ToggleLook? = null) =
    Toggle(playback.shuffle, Icons.Rounded.Shuffle, "Shuffle", look) { model.shuffle(it) }

@Composable
internal fun RepeatToggle(model: RemoteModel, playback: Playback, look: ToggleLook? = null) =
    Toggle(playback.repeat != Repeat.Off, if (playback.repeat == Repeat.One) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat, "Repeat", look) {
        model.repeat(when (playback.repeat) { Repeat.Off -> Repeat.All; Repeat.All -> Repeat.One; Repeat.One -> Repeat.Off })
    }

@Composable
private fun Toggle(on: Boolean, icon: ImageVector, label: String, look: ToggleLook?, enabled: Boolean = true, change: (Boolean) -> Unit) =
    if (look == null) IconToggleButton(on, change, enabled = enabled) { Icon(icon, label) }
    else IconToggleButton(on, change, look.modifier, enabled, colors = IconToggleButtonDefaults.colors(
        checkedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.28f), checkedContentColor = MaterialTheme.colorScheme.primary,
        uncheckedContainerColor = Color.Transparent, uncheckedContentColor = MaterialTheme.colorScheme.onSurface,
        disabledUncheckedContainerColor = Color.Transparent)) { Icon(icon, label, Modifier.size(look.glyph)) }
