package dev.rufinwear.wear.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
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
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Lyrics
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.clearAndSetSemantics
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
import androidx.wear.compose.material3.drawCircularProgressIndicator
import dev.rufinwear.protocol.Status
import dev.rufinwear.wear.Button
import dev.rufinwear.wear.Remote
import dev.rufinwear.wear.RemoteModel
import dev.rufinwear.wear.time
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** Six buttons or more side by side along the lower edge of a round screen of [size], the smaller the more there are. */
private class Rim(size: Dp, private val count: Int) {
    val way = size * when (count) { 6 -> 0.165f; 7 -> 0.155f; else -> 0.145f }
    private val radius = size / 2 - 2.dp - way / 2
    private val step = 2 * asin(way / 2 / radius)
    /** How far the button at [index] is from the middle of the screen. The lowest stay clear of the dots that tell the page. */
    fun at(index: Int): Pair<Dp, Dp> = (step * (index - (count - 1) / 2f)).let { radius * sin(it) to (radius - 6.dp) * cos(it) }
}

/** Where the player's buttons lead. */
class PlayerActions(val queue: () -> Unit, val lyrics: () -> Unit, val volume: () -> Unit, val devices: () -> Unit, val more: () -> Unit, val up: () -> Unit,
    val down: () -> Unit, val library: () -> Unit)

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
    val sought = remember { mutableStateOf<Float?>(null) }
    val up by rememberUpdatedState(actions.up)
    val down by rememberUpdatedState(actions.down)
    var turned by remember { mutableFloatStateOf(0f) }
    var volumeShown by remember { mutableIntStateOf(0) }
    var volumeVisible by remember { mutableStateOf(false) }
    val position = rememberPosition(model, remote, ambient)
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
            // One stroke opens one screen, even one that turns back.
            var opened = false
            detectVerticalDragGestures(onDragStart = { moved = 0f; opened = false }) { _, by ->
                moved += by
                if (!opened && abs(moved) >= SWIPE.toPx()) {
                    opened = true
                    if (moved < 0) up() else down()
                }
            }
        })
    ) {
        val height = maxHeight
        val width = maxWidth
        val large = width >= 225.dp
        if (cover != null && !ambient) Backdrop(cover)
        val settings = model.settings
        // Those only the phone offers, or the watch for its own music.
        val own = peer == null
        val ways = buildList<@Composable (Modifier, Dp) -> Unit> {
            if (own && !remote.onWatch && settings.shows(Button.Favorite)) add { at, glyph -> FavoriteToggle(model, playback, ToggleLook(at, glyph)) }
            if (settings.shows(Button.Devices)) add { at, glyph -> Way(Icons.Rounded.Devices, "Devices", at, glyph, peer != null || remote.onWatch || playback.castingTo != null, actions.devices) }
            if (settings.shows(Button.Lyrics)) add { at, glyph -> Way(Icons.Rounded.Lyrics, "Lyrics", at, glyph * 0.875f, onClick = actions.lyrics) }
            if (settings.shows(Button.Volume)) add { at, glyph -> Way(Icons.AutoMirrored.Rounded.VolumeUp, "Set volume", at, glyph, onClick = actions.volume) }
            if (peer != null) { if (settings.shows(Button.Continue)) add { at, glyph -> Way(Icons.Rounded.PhoneAndroid, "Continue on phone", at, glyph) { model.continueHere(peer.id) } } }
            else if (settings.shows(Button.Queue)) add { at, glyph -> Way(Icons.AutoMirrored.Rounded.QueueMusic, "Queue", at, glyph, onClick = actions.queue) }
            if (own && settings.shows(Button.Shuffle)) add { at, glyph -> ShuffleToggle(model, playback, ToggleLook(at, glyph)) }
            if (own && settings.shows(Button.Repeat)) add { at, glyph -> RepeatToggle(model, playback, ToggleLook(at, glyph)) }
            if (settings.shows(Button.Menu)) add { at, glyph -> Way(Icons.Rounded.MoreHoriz, "More", at, glyph, onClick = actions.more) }
        }
        // More than five don't fit in a row, so they follow the edge, and what is above them moves closer together.
        val rim = if (ways.size > 5) Rim(minOf(width, height), ways.size) else null
        if (playback.status == Status.Stopped && playback.title.isEmpty()) {
            Nothing(peer?.name, actions)
        } else Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            // Under the time.
            Spacer(Modifier.height(height * (if (large) 0.155f else 0.14f)))
            Text(playback.title, Modifier.padding(horizontal = width * 0.165f).fillMaxWidth()
                .then(if (ambient) Modifier else Modifier.basicMarquee(iterations = 3, spacing = MarqueeSpacing(28.dp))),
                style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center, maxLines = 1,
                overflow = if (ambient) TextOverflow.Ellipsis else TextOverflow.Clip)
            Text(playback.artist, Modifier.padding(horizontal = width * 0.13f), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            // Clear of the artist above and the time below, however little room is left.
            BoxWithConstraints(Modifier.weight(1f, fill = rim == null).fillMaxWidth().padding(top = if (large) 6.dp else 4.dp, bottom = if (large) 3.dp else 2.dp), Alignment.Center) {
                // The ring stays round when the lines around it leave it less than it would take.
                val ring = minOf(if (rim != null) { if (large) 78.dp else 64.dp } else if (large) 88.dp else 76.dp, maxHeight)
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(if (large) 8.dp else 4.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
                val seekable = !ambient && (peer != null || playback.canSeek)
                val side = if (rim != null) { if (large) 46.dp else 40.dp } else if (large) 54.dp else 48.dp
                Side(Icons.Rounded.SkipPrevious, "Previous", side, ambient, model::previous, "Back $seconds seconds", { model.skip(false) }.takeIf { seekable })
                PlayButton(model, remote, position, ring, ambient, sought)
                Side(Icons.Rounded.SkipNext, "Next", side, ambient, model::next, "Forward $seconds seconds", { model.skip(true) }.takeIf { seekable })
                }
            }
            // Where the song is, and on which device the sound is. Another device tells only the latter.
            val where = peer?.name ?: if (remote.onWatch) "Watch" else playback.castingTo
            // An always-on screen is drawn once a minute, too seldom for a time.
            val timed = !ambient && playback.durationMs > 0 && !playback.live
            Where(position, sought, playback.durationMs.takeIf { timed }, where, Modifier.padding(horizontal = if (large) 52.dp else 46.dp))
            if (rim != null) Spacer(Modifier.height(rim.way + 8.dp))
            // Five only fit a little smaller, and further up the sides.
            val many = ways.size > 4
            val way = if (large) { if (many) 40.dp else 46.dp } else { if (many) 34.dp else 40.dp }
            if (rim == null) Row(Modifier.alpha(if (ambient) 0f else 1f).padding(bottom = height * 0.058f).height(way)) {
                ways.forEachIndexed { index, button ->
                    val fromEnd = minOf(index, ways.lastIndex - index)
                    val rise = when {
                        ways.size <= 2 -> 0.dp
                        fromEnd == 0 -> if (many) { if (large) 30.dp else 26.dp } else { if (large) 16.dp else 14.dp }
                        fromEnd == 1 && many -> 4.dp
                        else -> 0.dp
                    }
                    button(Modifier.offset(y = -rise).size(way), 24.dp)
                }
            }
        }
        if (rim != null && !(playback.status == Status.Stopped && playback.title.isEmpty())) Box(Modifier.fillMaxSize().alpha(if (ambient) 0f else 1f), Alignment.Center) {
            ways.forEachIndexed { index, button -> rim.at(index).let { (x, y) -> button(Modifier.offset(x, y).size(rim.way), rim.way * 0.64f) } }
        }
        // Which ways a swipe up or down leads; the dots below tell of those to the sides.
        if (!ambient) {
            Hint(Icons.Rounded.KeyboardArrowDown, Modifier.align(Alignment.TopCenter).padding(top = height * 0.09f))
            if (rim == null) Hint(Icons.Rounded.KeyboardArrowUp, Modifier.align(Alignment.BottomCenter).padding(bottom = height * 0.045f))
        }
        AnimatedVisibility(volumeVisible && !ambient, enter = fadeIn(), exit = fadeOut()) { VolumeArc(playback.volume) }
    }
}

@Composable
internal fun Backdrop(cover: ImageBitmap, shade: Float = 0f) {
    Image(cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alpha = 0.62f * (1 - shade))
    // Dark at the top and the bottom, where the words are, whatever the cover looks like.
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
        0f to Color.Black.copy(alpha = 0.78f), 0.38f to Color.Black.copy(alpha = 0.60f), 0.62f to Color.Black.copy(alpha = 0.50f), 1f to Color.Black.copy(alpha = 0.85f))))
}

/** The line under the controls. It reads the position by itself, so that a second that passes draws no more than this and the ring. */
@Composable
private fun Where(position: State<Long>, sought: State<Float?>, duration: Long?, where: String?, modifier: Modifier) {
    val line by remember(position, sought, duration, where) { derivedStateOf {
        val to = sought.value
        // The raised buttons at the two ends leave room for one short line, so a device's name takes the length's place.
        when {
            duration == null -> where?.let { "On $it" }
            where == null || to != null -> "${time(to?.let { (it * duration).toLong() } ?: position.value)} / ${time(duration)}"
            else -> "${time(position.value)} · $where"
        }
    } }
    line?.let { Text(it, modifier, style = MaterialTheme.typography.labelSmall,
        color = if (where != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
}

/**
 * How much of the song was heard. Wear's own ring runs an animation for each step it takes, which for a song never
 * ends; this one looks the same, and does so only where it jumps.
 */
@Composable
private fun Played(progress: State<Float>, track: Color) {
    val shown = remember { Animatable(progress.value.coerceIn(0f, 1f)) }
    val spec by rememberUpdatedState(MaterialTheme.motionScheme.slowEffectsSpec<Float>())
    LaunchedEffect(progress) {
        snapshotFlow { progress.value.coerceIn(0f, 1f) }.collectLatest { to -> if (abs(to - shown.value) > JUMP) shown.animateTo(to, spec) else shown.snapTo(to) }
    }
    val colors = ProgressIndicatorDefaults.colors(trackColor = track)
    Spacer(Modifier.fillMaxSize().clearAndSetSemantics {}.drawBehind { drawCircularProgressIndicator(shown.value, colors, 5.dp) })
}

@Composable
private fun PlayButton(model: RemoteModel, remote: Remote, position: State<Long>, size: Dp, ambient: Boolean, seek: MutableState<Float?>) {
    val seeking = remember(seek) { { to: Float? -> seek.value = to } }
    val sought = seek.value
    val playback = remote.playback
    val playing = playback.status == Status.Playing
    val icon = if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow
    val button = size - 18.dp
    val haptics = LocalHapticFeedback.current
    Box(Modifier.size(size).ringSeek((playback.uri ?: playback.title).takeIf { playback.canSeek && playback.durationMs > 0 && !ambient }, button / size, seeking) {
        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        model.seekTo((it * playback.durationMs).toLong())
    }, Alignment.Center) {
        val duration = playback.durationMs
        val played = remember(position, duration) { derivedStateOf { if (duration > 0) position.value.toFloat() / duration else 0f } }
        val track = Color.White.copy(alpha = 0.22f)
        when {
            ambient -> Unit
            playback.loading -> CircularProgressIndicator(Modifier.fillMaxSize().semantics { contentDescription = "Loading" }, strokeWidth = 5.dp,
                colors = ProgressIndicatorDefaults.colors(trackColor = track))
            // Another device tells what it plays, not how far it is.
            playback.durationMs <= 0 -> Unit
            sought != null -> SeekPreview(played.value, sought, track)
            else -> Played(played, track)
        }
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
private fun Hint(icon: ImageVector, modifier: Modifier) =
    Icon(icon, null, modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Way(icon: ImageVector, label: String, modifier: Modifier, glyph: Dp, active: Boolean = false, onClick: () -> Unit) =
    IconButton(onClick, modifier) {
        Icon(icon, label, Modifier.size(glyph), tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
    }

@Composable
private fun Nothing(device: String?, actions: PlayerActions) = Column(Modifier.fillMaxSize().padding(horizontal = 28.dp),
    Arrangement.spacedBy(8.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
    Text(if (device == null) "Nothing is playing" else "Nothing on $device", style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    CompactButton(actions.library) { Text("Library") }
    CompactButton(actions.devices) { Text("Devices") }
}

/**
 * The ring while a finger seeks: what stays of the progress in full color, and in a paler one the stretch up to where
 * the song is now, or on to where it would go, with a dot at that place.
 */
@Composable
private fun SeekPreview(played: Float, sought: Float, track: Color) {
    val full = MaterialTheme.colorScheme.primary
    val pale = lerp(full, Color.White, 0.6f).copy(alpha = 0.6f)
    Canvas(Modifier.fillMaxSize().semantics { contentDescription = "Seeking" }) {
        val width = 8.dp.toPx()
        val radius = (size.minDimension - width) / 2
        fun arc(color: Color, from: Float, to: Float) = drawArc(color, -90f + 360f * from, 360f * (to - from), false,
            Offset(center.x - radius, center.y - radius), Size(radius * 2, radius * 2), style = Stroke(width, cap = StrokeCap.Round))
        arc(track, 0f, 1f)
        arc(pale, minOf(played, sought), maxOf(played, sought))
        if (minOf(played, sought) > 0f) arc(full, 0f, minOf(played, sought))
        val angle = (sought * 2 * PI - PI / 2).toFloat()
        drawCircle(Color.White, width * 0.75f, Offset(center.x + radius * cos(angle), center.y + radius * sin(angle)))
    }
}

/** The volume along the left edge while the crown turns. */
@Composable
private fun VolumeArc(volume: Float?) = Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.72f)), Alignment.Center) {
    val level = rememberUpdatedState(volume ?: 0f)
    CircularProgressIndicator(progress = { level.value }, Modifier.fillMaxSize().padding(5.dp), startAngle = 125f, endAngle = 235f, strokeWidth = 8.dp)
    Column(Modifier.semantics { contentDescription = "Volume" }, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.AutoMirrored.Rounded.VolumeUp, null, Modifier.size(28.dp))
        Text(if (volume == null) "Fixed volume" else "${Math.round(volume * 100)}%", style = MaterialTheme.typography.numeralSmall)
    }
}

/** Square enough to be felt, and round enough to stay inside the ring. */
private val Pressed = RoundedCornerShape(34)

/** A step of the ring that is animated: more than a second of any song but the shortest. */
private const val JUMP = 0.02f

private val SWIPE = 32.dp
internal const val CROWN_STEP = 40f
internal const val VOLUME_STEP = 0.04f
