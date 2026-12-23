package dev.rufinwear.wear.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.MarqueeSpacing
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Lyrics
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.FilledIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ProgressIndicatorDefaults
import androidx.wear.compose.material3.Text
import dev.rufinwear.protocol.Status
import dev.rufinwear.wear.Remote
import dev.rufinwear.wear.RemoteModel
import dev.rufinwear.wear.time
import kotlinx.coroutines.delay

/** Where the player's buttons lead. */
class PlayerActions(val queue: () -> Unit, val lyrics: () -> Unit, val devices: () -> Unit, val more: () -> Unit, val up: () -> Unit, val library: () -> Unit)

/**
 * What plays and its transport, in the three bands of the Wear media guidelines: what it is, the controls with the
 * progress around play, and the ways on. The crown turns the volume, as in Spotify, Symfonium and SimpleWear.
 */
@Composable
fun PlayerPage(model: RemoteModel, remote: Remote, cover: ImageBitmap?, ambient: Boolean, actions: PlayerActions) {
    val playback = remote.playback
    val peer = remote.peer
    val haptics = LocalHapticFeedback.current
    val seconds = model.settings.skipSeconds
    // Where a finger on the ring is, while it seeks.
    var sought by remember { mutableStateOf<Float?>(null) }
    val up by rememberUpdatedState(actions.up)
    var turned by remember { mutableFloatStateOf(0f) }
    var volumeShown by remember { mutableIntStateOf(0) }
    var volumeVisible by remember { mutableStateOf(false) }
    LaunchedEffect(volumeShown) { if (volumeShown > 0) { volumeVisible = true; delay(1_400); volumeVisible = false } }

    BoxWithConstraints(Modifier.fillMaxSize()
        .onRotaryScrollEvent { event ->
            turned += event.verticalScrollPixels
            val steps = (turned / CROWN_STEP).toInt()
            if (steps != 0) {
                turned -= steps * CROWN_STEP
                model.turnVolume(steps * VOLUME_STEP)
                haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                volumeShown++
            }
            true
        }
        .requestFocusOnHierarchyActive().focusable()
        .then(if (ambient) Modifier else Modifier.pointerInput(Unit) {
            var moved = 0f
            detectVerticalDragGestures(onDragStart = { moved = 0f }) { _, by ->
                val before = moved
                moved += by
                if (before > -SWIPE.toPx() && moved <= -SWIPE.toPx()) up()
            }
        })
    ) {
        val height = maxHeight
        val width = maxWidth
        val large = width >= 225.dp
        if (cover != null && !ambient) Backdrop(cover)
        if (playback.status == Status.Stopped && playback.title.isEmpty()) {
            Nothing(peer?.name, actions)
        } else Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            // Under the time.
            Spacer(Modifier.height(height * (if (large) 0.155f else 0.14f)))
            Text(playback.title, Modifier.padding(horizontal = width * 0.165f).fillMaxWidth()
                .then(if (ambient) Modifier else Modifier.basicMarquee(iterations = 3, spacing = MarqueeSpacing(28.dp))),
                style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center, maxLines = 1,
                overflow = if (ambient) TextOverflow.Ellipsis else TextOverflow.Clip)
            val at = sought
            Text(if (at == null) playback.artist else "${time((at * playback.durationMs).toLong())} / ${time(playback.durationMs)}", Modifier.padding(horizontal = width * 0.13f), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(Modifier.weight(1f).fillMaxWidth(), Arrangement.spacedBy(if (large) 8.dp else 4.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
                val seekable = !ambient && (peer != null || playback.canSeek)
                val side = if (large) 54.dp else 48.dp
                Side(Icons.Rounded.SkipPrevious, "Previous", side, ambient, model::previous, "Back $seconds seconds", { model.skip(false) }.takeIf { seekable })
                PlayButton(model, remote, if (large) 88.dp else 76.dp, ambient, sought) { sought = it }
                Side(Icons.Rounded.SkipNext, "Next", side, ambient, model::next, "Forward $seconds seconds", { model.skip(true) }.takeIf { seekable })
            }
            // The device's name takes the place of the buttons' labels: it says where the sound is.
            val where = peer?.name ?: playback.castingTo
            if (where != null) Text("On $where", Modifier.padding(horizontal = 40.dp), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            // Along the round edge, so four fit.
            Row(Modifier.alpha(if (ambient) 0f else 1f).padding(bottom = height * 0.045f)) {
                val way = if (large) 46.dp else 40.dp
                val edge = Modifier.offset(y = if (large) (-16).dp else (-14).dp).size(way)
                val middle = Modifier.size(way)
                Way(Icons.Rounded.Devices, "Devices", edge, peer != null || playback.castingTo != null, actions.devices)
                Way(Icons.Rounded.Lyrics, "Lyrics", middle, onClick = actions.lyrics)
                if (peer != null) Way(Icons.Rounded.PhoneAndroid, "Continue on phone", middle) { model.continueHere(peer.id) }
                else Way(Icons.AutoMirrored.Rounded.QueueMusic, "Queue", middle, onClick = actions.queue)
                Way(Icons.Rounded.MoreHoriz, "More", edge, onClick = actions.more)
            }
        }
        AnimatedVisibility(volumeVisible && !ambient, enter = fadeIn(), exit = fadeOut()) { VolumeArc(playback.volume) }
    }
}

@Composable
internal fun Backdrop(cover: ImageBitmap, shade: Float = 0f) {
    Image(cover, null, Modifier.fillMaxSize().alpha(0.62f * (1 - shade)), contentScale = ContentScale.Crop)
    // Dark at the top and the bottom, where the words are, whatever the cover looks like.
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
        0f to Color.Black.copy(alpha = 0.78f), 0.38f to Color.Black.copy(alpha = 0.60f), 0.62f to Color.Black.copy(alpha = 0.50f), 1f to Color.Black.copy(alpha = 0.85f))))
}

@Composable
private fun PlayButton(model: RemoteModel, remote: Remote, size: Dp, ambient: Boolean, sought: Float?, seeking: (Float?) -> Unit) {
    val playback = remote.playback
    val playing = playback.status == Status.Playing
    val position by produceState(remote.position(model.clock()), remote, ambient) {
        while (true) { value = remote.position(model.clock()); delay(if (ambient) 60_000L else 500L) }
    }
    val icon = if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow
    val button = size - 22.dp
    val haptics = LocalHapticFeedback.current
    Box(Modifier.size(size).ringSeek((playback.uri ?: playback.title).takeIf { playback.canSeek && playback.durationMs > 0 && !ambient }, button / size, seeking) {
        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        model.seekTo((it * playback.durationMs).toLong())
    }, Alignment.Center) {
        // Another device tells what it plays, not how far it is.
        if (playback.durationMs > 0 && !ambient) CircularProgressIndicator(
            progress = { sought ?: (position.toFloat() / playback.durationMs) }, Modifier.fillMaxSize(), strokeWidth = if (sought == null) 5.dp else 8.dp,
            colors = ProgressIndicatorDefaults.colors(trackColor = Color.White.copy(alpha = 0.22f)))
        val inner = Modifier.size(button)
        if (ambient) IconButton({ model.playPause() }, inner) { Icon(icon, if (playing) "Pause" else "Play", Modifier.size(32.dp)) }
        else FilledIconButton({ model.playPause() }, inner, shapes = IconButtonDefaults.animatedShapes(pressedShape = Pressed)) {
            Icon(icon, if (playing) "Pause" else "Play", Modifier.size(34.dp))
        }
    }
}

@Composable
private fun Side(icon: ImageVector, label: String, size: Dp, ambient: Boolean, onClick: () -> Unit, longLabel: String, onLongClick: (() -> Unit)?) =
    IconButton(onClick, Modifier.size(size).alpha(if (ambient) 0f else 1f), onLongClick = onLongClick, onLongClickLabel = longLabel) { Icon(icon, label, Modifier.size(32.dp)) }

@Composable
private fun Way(icon: ImageVector, label: String, modifier: Modifier, active: Boolean = false, onClick: () -> Unit) =
    IconButton(onClick, modifier) {
        Icon(icon, label, Modifier.size(24.dp), tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
    }

@Composable
private fun Nothing(device: String?, actions: PlayerActions) = Column(Modifier.fillMaxSize().padding(horizontal = 28.dp),
    Arrangement.spacedBy(8.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
    Text(if (device == null) "Nothing is playing" else "Nothing on $device", style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    CompactButton(actions.library) { Text("Library") }
    CompactButton(actions.devices) { Text("Devices") }
}

/** The volume along the left edge while the crown turns. */
@Composable
private fun VolumeArc(volume: Float?) = Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.72f)), Alignment.Center) {
    CircularProgressIndicator(progress = { volume ?: 0f }, Modifier.fillMaxSize().padding(5.dp), startAngle = 125f, endAngle = 235f, strokeWidth = 8.dp)
    Column(Modifier.semantics { contentDescription = "Volume" }, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.AutoMirrored.Rounded.VolumeUp, null, Modifier.size(28.dp))
        Text(if (volume == null) "Fixed volume" else "${Math.round(volume * 100)}%", style = MaterialTheme.typography.numeralSmall)
    }
}

/** Square enough to be felt, and round enough to stay inside the ring. */
private val Pressed = RoundedCornerShape(34)

private val SWIPE = 32.dp
private const val CROWN_STEP = 40f
private const val VOLUME_STEP = 0.04f
