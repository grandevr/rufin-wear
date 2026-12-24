package dev.rufinwear.wear.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.BasicSwipeToDismissBox
import androidx.wear.compose.foundation.SwipeToDismissValue
import androidx.wear.compose.foundation.rememberSwipeToDismissBoxState
import androidx.wear.compose.foundation.hierarchicalFocusGroup

/**
 * A screen pulled in from the top or the bottom of the player, which the navigation can't do. It goes back with a
 * swipe to the right, the back button, or a drag that starts where its list ends and leads back to the player.
 */
@Composable
fun Sheet(visible: Boolean, fromTop: Boolean, close: () -> Unit, content: @Composable () -> Unit) {
    val side = if (fromTop) -1 else 1
    // A screen swiped away to the right has left; it must not come back to slide off a second time.
    var swiped by remember { mutableStateOf(false) }
    LaunchedEffect(visible) { if (visible) swiped = false }
    AnimatedVisibility(visible, enter = slideInVertically { side * it }, exit = if (swiped) ExitTransition.None else slideOutVertically { side * it }) {
        val leave by rememberUpdatedState(close)
        val reach = with(LocalDensity.current) { PULL.toPx() }
        // A list takes the drags while it can scroll; what it leaves over pulls the screen away.
        val pull = remember(side, reach) {
            object : NestedScrollConnection {
                var pulled = 0f
                /** Whether this drag has moved the list. One that did never closes the screen, however far it goes on. */
                var scrolled = false
                fun begin() { pulled = 0f; scrolled = false }
                fun drag(by: Float) {
                    val before = pulled
                    pulled = maxOf(0f, pulled + by * side)
                    if (before < reach && pulled >= reach) leave()
                }
                override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                    if (source == NestedScrollSource.UserInput) {
                        if (consumed.y != 0f) scrolled = true
                        if (!scrolled) drag(available.y)
                    }
                    return Offset.Zero
                }
                override suspend fun onPreFling(available: Velocity): Velocity { begin(); return Velocity.Zero }
            }
        }
        BackHandler { leave() }
        val swipe = rememberSwipeToDismissBoxState()
        // Seen before the box puts itself back, which it does before it says that it was swiped away.
        if (swipe.currentValue == SwipeToDismissValue.Dismissed) SideEffect { swiped = true }
        // The whole box goes: it paints black behind whatever it holds, which would cover the player for a moment.
        Box(Modifier.graphicsLayer { alpha = if (swiped) 0f else 1f }) {
            BasicSwipeToDismissBox(onDismissed = { leave() }, state = swipe) { behind ->
                if (!behind && !swiped) Box(Modifier.fillMaxSize().background(Color.Black).hierarchicalFocusGroup(true).nestedScroll(pull)
                    // A screen with nothing to scroll is pulled directly, and nothing here reaches the player.
                    .pointerInput(side) { detectVerticalDragGestures(onDragStart = { pull.begin() }) { _, by -> pull.drag(by) } }) { content() }
            }
        }
    }
}

private val PULL = 40.dp
