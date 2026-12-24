package dev.rufinwear.wear.ui

import android.view.View
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import dev.rufinwear.wear.Remote
import dev.rufinwear.wear.RemoteModel
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * The volume as a half circle over the top, from nothing at the left to all of it at the right. A finger drags along
 * it or taps it; the crown and the two buttons step. A swipe back still works from the lower half.
 */
@Composable
fun VolumeScreen(model: RemoteModel, remote: Remote) {
    val peer = remote.peer
    val volume = remote.playback.volume
    // Rufin fixes the phone's volume for some outputs. Another device doesn't tell its volume, but takes one.
    val fixed = volume == null && peer == null
    var turned by remember { mutableFloatStateOf(0f) }
    // No clock here: the top end of the bar is where it would be.
    ScreenScaffold(timeText = {}) {
        Box(Modifier.fillMaxSize()
            .onRotaryScrollEvent { event ->
                turned += event.verticalScrollPixels
                val steps = (turned / CROWN_STEP).toInt()
                if (steps != 0) { turned -= steps * CROWN_STEP; model.turnVolume(steps * VOLUME_STEP) }
                true
            }
            .requestFocusOnHierarchyActive().focusable()
            .arcInput(!fixed) { model.setVolume(it) }, Alignment.Center) {
            val full = MaterialTheme.colorScheme.primary
            val track = Color.White.copy(alpha = 0.22f)
            Canvas(Modifier.fillMaxSize().semantics { contentDescription = "Volume bar" }) {
                val width = 12.dp.toPx()
                val radius = size.minDimension / 2 - width
                val corner = Offset(center.x - radius, center.y - radius)
                fun arc(color: Color, share: Float) = drawArc(color, 180f, 180f * share, false, corner, Size(radius * 2, radius * 2), style = Stroke(width, cap = StrokeCap.Round))
                arc(track, 1f)
                if (volume != null) {
                    if (volume > 0f) arc(full, volume)
                    val angle = (PI * (1 + volume)).toFloat()
                    drawCircle(Color.White, width * 0.7f, Offset(center.x + radius * cos(angle), center.y + radius * sin(angle)))
                }
            }
            Column(Modifier.padding(start = 34.dp, top = 24.dp, end = 34.dp), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
                Text(peer?.name ?: "Volume", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (fixed) "Fixed volume" else volume?.let { "${Math.round(it * 100)}%" } ?: "–", style = if (fixed) MaterialTheme.typography.titleMedium else MaterialTheme.typography.numeralSmall)
                if (!fixed) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilledTonalIconButton({ model.turnVolume(-0.05f) }) { Icon(Icons.Rounded.Remove, "Quieter") }
                    FilledTonalIconButton({ model.turnVolume(0.05f) }) { Icon(Icons.Rounded.Add, "Louder") }
                }
                if (peer != null && volume == null) Text("Its level isn't known yet", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            }
        }
    }
}

/** Takes a tap or a drag near the upper half of the edge and tells the level there, from 0 to 1. */
@Composable
private fun Modifier.arcInput(enabled: Boolean, set: (Float) -> Unit): Modifier {
    val choose by rememberUpdatedState(set)
    val view: View = LocalView.current
    if (!enabled) return this
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val middle = Offset(size.width / 2f, size.height / 2f)
            val start = down.position - middle
            // A little under the ends still counts, so that nothing and all of it are easy to hit.
            if (start.y > UNDER.toPx() || start.getDistance() < size.width / 2f * INNER) return@awaitEachGesture
            // Neither the screen's swipe back nor the system's may take the finger from here.
            view.parent?.requestDisallowInterceptTouchEvent(true)
            down.consume()
            var level = level(start)
            choose(level)
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                change.consume()
                if (!change.pressed) break
                val finger = change.position - middle
                // Past an end it stays at that end.
                val next = level(finger)
                if (next != level) { level = next; choose(level) }
            }
        }
    }
}

/** The level at a point: 0 left of the middle, 1 right of it. Under the middle it is that of the nearer end. */
private fun level(from: Offset): Float =
    if (from.y > 0) { if (from.x < 0) 0f else 1f } else (0.5 + atan2(from.x, -from.y) / PI).toFloat().coerceIn(0f, 1f)

/** How far out from the middle, of the way to the edge, a finger is taken to mean the bar. */
private const val INNER = 0.66f
private val UNDER = 14.dp
