package dev.rufinwear.wear.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.compose.ui.focus.FocusRequester
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import dev.rufinwear.protocol.LyricLine
import dev.rufinwear.protocol.LyricsState
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Status
import dev.rufinwear.wear.Remote
import dev.rufinwear.wear.RemoteModel
import dev.rufinwear.wear.Trouble
import dev.rufinwear.wear.trouble
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/**
 * The words of what plays. Timed ones move along with the song, and a tap on a line goes there. They keep the screen on
 * only while they are [inView].
 */
@Composable
fun LyricsScreen(model: RemoteModel, remote: Remote, cover: ImageBitmap?, ambient: Boolean, inView: () -> Boolean = { true }) {
    val song = remote.song
    var lyrics by remember(song) { mutableStateOf(song?.let(model::lyricsAtHand)) }
    var trouble by remember(song) { mutableStateOf<Trouble?>(null) }
    var retries by remember { mutableIntStateOf(0) }
    LaunchedEffect(song, retries) {
        if (song == null || lyrics != null) return@LaunchedEffect
        trouble = null
        try { lyrics = model.lyrics(song) } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            trouble = failure.trouble()
        }
    }
    val shown = lyrics
    val failed = trouble
    when {
        song == null -> Message("Nothing is playing", "")
        failed != null -> ScreenScaffold { TroubleMessage(failed, model::openOnPhone) { retries++ } }
        shown == null -> ScreenScaffold { Busy() }
        shown.state == LyricsState.Instrumental -> Message("Instrumental", remote.playback.title)
        shown.state != LyricsState.Found -> Message("No lyrics found", remote.playback.title)
        else -> {
            if (cover != null && !ambient) Backdrop(cover, 0.72f)
            // Each song starts at its own top.
            androidx.compose.runtime.key(song) { Lines(model, remote, shown, ambient, inView) }
        }
    }
}

@Composable
private fun Message(title: String, text: String) = ScreenScaffold {
    Column(Modifier.fillMaxSize().padding(horizontal = 26.dp), Arrangement.spacedBy(6.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
        Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        if (text.isNotEmpty()) Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

/** The line that is sung, and how many of its words have begun. */
internal data class Sung(val line: Int, val words: Int)

/** What is sung at [ms]; line -1 before the first. */
internal fun List<LyricLine>.sung(ms: Long): Sung {
    val line = indexOfLast { it.startMs != null && it.startMs!! <= ms }
    return Sung(line, getOrNull(line)?.words?.count { it.startMs <= ms } ?: 0)
}

/** How long after [ms] something else is sung; null when nothing follows. */
internal fun List<LyricLine>.untilNext(ms: Long): Long? =
    listOfNotNull(firstOrNull { (it.startMs ?: -1) > ms }?.startMs, getOrNull(sung(ms).line)?.words?.firstOrNull { it.startMs > ms }?.startMs).minOrNull()?.minus(ms)

/** The lines worth a row: a timed one without words is a pause in the singing, and shows only when it lasts. */
internal fun List<LyricLine>.rows(): List<LyricLine> = filterIndexed { index, line ->
    val next = getOrNull(index + 1)?.startMs
    line.text.isNotEmpty() || line.startMs == null || (next != null && next - line.startMs!! >= PAUSE)
}

@Composable
private fun Lines(model: RemoteModel, remote: Remote, lyrics: Reply.Lyrics, ambient: Boolean, inView: () -> Boolean) {
    val lines = remember(lyrics) { lyrics.lines.rows() }
    val timed = remember(lines) { lines.any { it.startMs != null } }
    val follows = timed && remote.lyricsPosition(model.clock()) != null
    val sung by produceState(Sung(-1, 0), lines, remote, ambient) {
        while (timed) {
            val at = (remote.lyricsPosition(model.clock()) ?: break) + AHEAD
            value = lines.sung(at)
            if (ambient || !remote.sings) break
            delay((lines.untilNext(at) ?: break).coerceAtLeast(16))
        }
    }
    val list = rememberLazyListState()
    val focus = remember { FocusRequester() }
    // The screen follows the song until the person scrolls, and again a while after.
    var moving by remember { mutableStateOf(false) }
    var held by remember { mutableStateOf(false) }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress && !moving }.collectLatest { byHand -> if (byHand) held = true else if (held) { delay(HOLD); held = false } }
    }
    val header = if (timed && !follows) 1 else 0
    LaunchedEffect(sung.line, held, follows) {
        if (held || !follows) return@LaunchedEffect
        moving = true
        try { list.center(sung.line.coerceAtLeast(0) + header) } finally { moving = false }
    }
    val view = LocalView.current
    val onTop by rememberUpdatedState(inView)
    val lit by remember { derivedStateOf { onTop() } }
    val awake = lit && follows && remote.playback.status == Status.Playing && model.settings.lyricsAwake
    DisposableEffect(view, awake) { view.keepScreenOn = awake; onDispose { view.keepScreenOn = false } }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val half = maxHeight / 2
        val side = maxWidth * 0.115f
        ScreenScaffold(list) {
            LazyColumn(Modifier.fillMaxSize().rotaryScrollable(RotaryScrollableDefaults.behavior(list), focus).requestFocusOnHierarchyActive(), list,
                contentPadding = PaddingValues(start = side, end = side, top = if (follows) half else half * 0.5f, bottom = half),
                verticalArrangement = Arrangement.spacedBy(2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (header == 1) item { Small("Tap the line you hear to follow along") }
                itemsIndexed(lines) { index, line ->
                    val active = index == sung.line
                    // Only the line that is sung is drawn again as its words come.
                    Line(line, active, if (active) sung.words else 0, follows, ambient, line.startMs?.takeIf { remote.peer != null || remote.playback.canSeek }?.let { { held = false; model.sing(it) } })
                }
                if (lyrics.credit.isNotEmpty()) item { Small(lyrics.credit) }
            }
        }
    }
}

@Composable
private fun Small(text: String) = Text(text, Modifier.fillMaxWidth().padding(vertical = 8.dp), style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)

@Composable
private fun Line(line: LyricLine, active: Boolean, words: Int, follows: Boolean, ambient: Boolean, go: (() -> Unit)?) {
    val scale by animateFloatAsState(if (active || !follows) 1f else 0.88f, label = "scale")
    val bright = MaterialTheme.colorScheme.onSurface
    val dim = bright.copy(alpha = 0.5f)
    val color by animateColorAsState(if (active || !follows) bright else dim, label = "color")
    Column(Modifier.fillMaxWidth().then(if (go == null || ambient) Modifier else Modifier.clickable(onClickLabel = "Play from here", onClick = go))
        .semantics { selected = active }.padding(vertical = 5.dp).graphicsLayer { scaleX = scale; scaleY = scale }, horizontalAlignment = Alignment.CenterHorizontally) {
        val style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
        if (active && line.words.isNotEmpty() && follows) Text(buildAnnotatedString {
            line.words.forEachIndexed { index, word -> withStyle(SpanStyle(if (index < words) MaterialTheme.colorScheme.primary else bright.copy(alpha = 0.6f))) { append(word.text) } }
        }, style = style, textAlign = TextAlign.Center)
        else Text(line.text.ifEmpty { if (line.startMs != null) "♪" else "" }, color = if (active && !ambient) MaterialTheme.colorScheme.primary else color, style = style, textAlign = TextAlign.Center)
        if (line.reading.isNotEmpty()) Under(line.reading, color)
        if (line.translation.isNotEmpty()) Under(line.translation, color)
    }
}

@Composable
private fun Under(text: String, color: Color) = Text(text, color = color.copy(alpha = color.alpha * 0.85f), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)

/** Brings the row [index] to the middle of the screen. */
private suspend fun LazyListState.center(index: Int) {
    fun row() = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
    if (row() == null) scrollToItem(index)
    val row = row() ?: return
    animateScrollBy(row.offset + row.size / 2f - (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2f)
}

/** The line takes a moment to move to the middle, and so does the eye. */
private const val AHEAD = 150L
private const val HOLD = 3_000L
private const val PAUSE = 4_000L
