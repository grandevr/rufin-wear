package dev.rufinwear.wear.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import dev.rufinwear.wear.Remote
import dev.rufinwear.wear.RemoteModel
import dev.rufinwear.wear.Trouble
import dev.rufinwear.wear.told
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun rememberCover(model: RemoteModel, key: String?, size: Dp): State<ImageBitmap?> {
    val pixels = with(LocalDensity.current) { size.roundToPx() }
    // One that was shown before is there from the first frame on.
    return produceState(key?.let { model.coverAtHand(it, pixels) }, key, pixels) { value = key?.let { model.cover(it, pixels) } }
}

/** A cover with the color it gives the screens. */
class Backing(val image: ImageBitmap, val seed: Color?)

/** The cover behind the player: nothing at first, then a coarse one that comes fast, then the one of [size]. */
@Composable
fun rememberBackdrop(model: RemoteModel, key: String?, size: Dp, prepare: Any?): State<Backing?> {
    val density = LocalDensity.current
    val fine = with(density) { size.roundToPx() }
    val coarse = with(density) { COARSE.roundToPx() }
    LaunchedEffect(key, prepare) {
        if (key == null || prepare == null) return@LaunchedEffect
        // Not for songs that are skipped past, and after this one's own cover.
        delay(SETTLED)
        model.prepareNext(coarse, fine)
    }
    return produceState<Backing?>(null, key, fine) {
        if (key == null) { value = null; return@produceState }
        val atHand = model.coverAtHand(key, fine) ?: model.coverAtHand(key, coarse)
        val seed = model.seedAtHand(key)
        value = if (atHand != null && seed != null) Backing(atHand, seed.color) else null
        val first = launch { model.cover(key, coarse)?.let { val backing = Backing(it, model.seed(key, it)); if (value == null) value = backing } }
        val cover = model.cover(key, fine)
        first.join()
        if (cover != null && cover !== value?.image) value = Backing(cover, model.seed(key, cover))
    }
}

private val COARSE = 24.dp
private const val SETTLED = 1_500L

/** A cover, or [fallback] in its place. */
@Composable
fun Cover(model: RemoteModel, key: String?, fallback: ImageVector, round: Boolean = false, size: Dp = 36.dp) {
    val shape = if (round) CircleShape else RoundedCornerShape(8.dp)
    val cover = rememberCover(model, key, size).value
    if (cover != null) Image(cover, null, Modifier.size(size).clip(shape), contentScale = ContentScale.Crop)
    else Box(Modifier.size(size).background(MaterialTheme.colorScheme.surfaceContainerHigh, shape), Alignment.Center) {
        Icon(fallback, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun rowColors(selected: Boolean) = if (selected) ButtonDefaults.buttonColors(
    containerColor = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
    secondaryContentColor = MaterialTheme.colorScheme.onPrimaryContainer, iconColor = MaterialTheme.colorScheme.onPrimaryContainer,
) else ButtonDefaults.filledTonalButtonColors()

/** A row of any list: a cover or an icon, a title, and what goes with it. */
@Composable
fun TransformingLazyColumnItemScope.ListRow(
    title: String,
    onClick: () -> Unit,
    spec: TransformationSpec,
    subtitle: String = "",
    selected: Boolean = false,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    icon: @Composable () -> Unit,
) = Button(
    onClick = onClick, onLongClick = onLongClick, onLongClickLabel = longClickLabel, enabled = enabled,
    modifier = Modifier.fillMaxWidth().transformedHeight(this, spec),
    transformation = SurfaceTransformation(spec),
    colors = rowColors(selected),
    icon = { icon() },
    secondaryLabel = subtitle.takeIf { it.isNotEmpty() }?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
    label = { Text(title, maxLines = if (subtitle.isEmpty()) 2 else 1, overflow = TextOverflow.Ellipsis) },
)

/**
 * Where the song is, told once a second as the second changes, and not at all while it stands or the screen is dimmed:
 * each time is drawn. It is to be read as far down as it is shown.
 */
@Composable
fun rememberPosition(model: RemoteModel, remote: Remote, ambient: Boolean = false): State<Long> =
    produceState(remote.position(model.clock()), remote, ambient) {
        while (true) {
            val at = remote.position(model.clock())
            value = at
            if (ambient || !remote.sings || remote.playback.run { durationMs <= 0 || at >= durationMs }) break
            delay(1_000 - at % 1_000 + 5)
        }
    }

@Composable
fun Busy() = Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }

/** What is wrong, in the middle of the screen, with the way out of it. */
@Composable
fun TroubleMessage(trouble: Trouble, openOnPhone: () -> Unit, saved: (() -> Unit)? = null, retry: (() -> Unit)? = null) {
    val told = trouble.told()
    Column(Modifier.fillMaxSize().padding(horizontal = 26.dp), Arrangement.spacedBy(6.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
        Text(told.title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Text(told.text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        if (told.onPhone) CompactButton(openOnPhone) { Text("Open on phone") }
        else if (retry != null) CompactButton(retry) { Text("Try again") }
        if (saved != null) CompactButton(saved) { Text("On this watch") }
    }
}
