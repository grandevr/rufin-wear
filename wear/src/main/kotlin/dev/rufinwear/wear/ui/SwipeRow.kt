package dev.rufinwear.wear.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * A row that a swipe to the left takes away, and a short or slow one opens to its buttons. A swipe to the right is
 * left alone, as it leads back to the player: Wear's own SwipeToReveal keeps that one from the screen behind it.
 *
 * [gone] rows offer to be brought back. [open] says whether the buttons stay in view, which only one row's do.
 */
@Composable
fun SwipeRow(
    gone: Boolean, open: Boolean, onOpen: (Boolean) -> Unit, remove: () -> Unit, undo: () -> Unit,
    /** Null where there is no way further up. */
    up: (() -> Unit)?,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    var width by remember { mutableFloatStateOf(0f) }
    val buttons = with(LocalDensity.current) { (if (up == null) SLOT else SLOT * 2).toPx() }
    /** How far the row is to the left of its place. */
    val pulled = remember { Animatable(0f) }
    var dragged by remember { mutableStateOf(false) }
    LaunchedEffect(gone, open, buttons, width, dragged) {
        if (width == 0f || dragged) return@LaunchedEffect
        val to = if (gone) width else if (open) buttons else 0f
        // One that comes back into view is where it was.
        pulled.animateTo(to)
    }
    val rests by rememberUpdatedState(if (open) buttons else 0f)
    val left by rememberUpdatedState(gone)
    val space by rememberUpdatedState(buttons)
    val opened by rememberUpdatedState(onOpen)
    val removed by rememberUpdatedState(remove)
    Box(modifier.fillMaxWidth().onSizeChanged { width = it.width.toFloat() }.pointerInput(Unit) {
        val fast = FAST.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (left) return@awaitEachGesture
            val from = rests
            val velocity = VelocityTracker().apply { addPointerInputChange(down) }
            var at = from
            val start = awaitHorizontalTouchSlopOrCancellation(down.id) { change, over ->
                if (over < 0 || from > 0f) { change.consume(); at -= over }
            } ?: return@awaitEachGesture
            fun far() = at > space + (size.width - space) * FAR
            fun move() { at = at.coerceIn(0f, size.width.toFloat()); scope.launch { pulled.snapTo(at) } }
            dragged = true
            move()
            var beyond = far()
            horizontalDrag(start.id) { change ->
                velocity.addPointerInputChange(change)
                at -= change.positionChange().x
                change.consume()
                move()
                if (far() != beyond) { beyond = far(); if (beyond) haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate) }
            }
            val speed = -velocity.calculateVelocity().x
            when {
                speed > -fast && far() || speed > fast && at > size.width * QUICK -> { opened(false); removed() }
                else -> opened(speed > -fast && (at > space / 2 || speed > fast))
            }
            dragged = false
        }
    }) {
        val shown by remember { derivedStateOf { pulled.value > 0f } }
        if (gone) FilledTonalButton(undo, Modifier.fillMaxWidth().padding(horizontal = 14.dp).graphicsLayer { alpha = (pulled.value / size.width * 2 - 1).coerceIn(0f, 1f) }) {
            Text("Undo", Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
        } else if (shown) Row(
            Modifier.matchParentSize(), Arrangement.End,
        ) {
            // As wide as the row has made room for: what is pulled further makes the one that removes wider.
            Row(Modifier.fillMaxHeight().layout { measurable, constraints ->
                val room = pulled.value.roundToInt().coerceIn(0, constraints.maxWidth)
                val placed = measurable.measure(constraints.copy(minWidth = room, maxWidth = room))
                layout(room, placed.height) { placed.place(0, 0) }
            }.graphicsLayer { alpha = (pulled.value / space).coerceIn(0f, 1f) }) {
                val slot = SLOT - GAP
                if (up != null) Slot(Icons.Rounded.ArrowUpward, "Move up", up, Modifier.padding(start = GAP).width(slot), false)
                Slot(Icons.Rounded.Delete, "Remove", remove, Modifier.padding(start = GAP).weight(1f), true)
            }
        }
        Box(Modifier.offset { IntOffset(-pulled.value.roundToInt(), 0) }.graphicsLayer { alpha = if (gone && pulled.value >= width) 0f else 1f }) { content() }
    }
}

@Composable
private fun Slot(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier, removes: Boolean) = Button(onClick, modifier.fillMaxHeight(),
    colors = if (removes) ButtonDefaults.buttonColors(MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
        else ButtonDefaults.filledTonalButtonColors(),
    contentPadding = PaddingValues(0.dp)) {
    Box(Modifier.fillMaxWidth(), Alignment.Center) { Icon(icon, label, Modifier.size(24.dp)) }
}

/** The room of one button with the gap before it. */
private val SLOT = 52.dp
private val GAP = 4.dp
private val FAST = 300.dp

/** How much of the way past the buttons takes a row out, and how much of the row's width does when it is quick. */
private const val FAR = 0.4f
private const val QUICK = 0.35f
