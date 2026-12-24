package dev.rufinwear.wear.ui

import android.view.View
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2

/**
 * Lets a finger seek on the ring that fills this square: by a drag along it, or by a tap on it, outside of [button],
 * the part of the width the button in the middle takes. A drag across the ring is left to the swipes of the screen.
 * Another [song] ends a drag, which was meant for the one before; null is one that can't seek.
 * [move] tells where the finger is, from 0 to 1, and null when it lifts; [seek] tells where it lifted.
 */
@Composable
fun Modifier.ringSeek(song: Any?, button: Float, move: (Float?) -> Unit, seek: (Float) -> Unit): Modifier {
    val moved by rememberUpdatedState(move)
    val sought by rememberUpdatedState(seek)
    val view: View = LocalView.current
    if (song == null) return this
    return pointerInput(song, button) {
        awaitEachGesture {
            // Before the button in the middle and the screen's swipes, which would otherwise take the finger first.
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val middle = Offset(size.width / 2f, size.height / 2f)
            val radius = size.width / 2f
            val start = down.position - middle
            if (start.getDistance() < radius * GRIP || start.getDistance() > radius * REACH) return@awaitEachGesture
            var at: Float? = null
            var angle = start.turn()
            try {
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                    val finger = change.position - middle
                    if (!change.pressed) {
                        val tapped = at == null && start.getDistance() > radius * button && change.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis
                        if (tapped) at = finger.turn()
                        at?.let { change.consume(); sought(it) }
                        break
                    }
                    if (at == null) {
                        val drag = change.position - down.position
                        if (drag.getDistance() < viewConfiguration.touchSlop) continue
                        val along = abs(drag.x * start.y - drag.y * start.x)
                        val across = abs(drag.x * start.x + drag.y * start.y)
                        if (along <= across) break
                        // Neither may the system take a drag to the right for its swipe back.
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                        angle = finger.turn()
                        at = angle
                    }
                    // By how far the finger went, so passing the top stops at the end instead of starting over.
                    val step = (finger.turn() - angle).let { if (it > 0.5f) it - 1 else if (it < -0.5f) it + 1 else it }
                    angle = finger.turn()
                    at = (at + step).coerceIn(0f, 1f)
                    change.consume()
                    moved(at)
                }
            } finally { moved(null) }
        }
    }
}

/** How far round this is, clockwise from the top, from 0 to 1. */
private fun Offset.turn(): Float = ((atan2(x, -y) / (2 * PI)).toFloat()).mod(1f)

/** A finger covers more than the ring, so a drag may start this far inside of it, or outside. Further in, swipes start. */
private const val GRIP = 0.76f
private const val REACH = 1.2f
