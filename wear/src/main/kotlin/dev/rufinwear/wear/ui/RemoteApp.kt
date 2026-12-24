package dev.rufinwear.wear.ui

import android.util.Base64
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavHostController
import androidx.wear.compose.foundation.hierarchicalFocusGroup
import androidx.wear.compose.foundation.pager.HorizontalPager
import androidx.wear.compose.foundation.pager.PagerState
import androidx.wear.compose.foundation.pager.rememberPagerState
import androidx.wear.compose.material3.AnimatedPage
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.HorizontalPagerScaffold
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import dev.rufinwear.protocol.Node
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.Wire
import dev.rufinwear.wear.Remote
import dev.rufinwear.wear.RemoteModel
import dev.rufinwear.wear.Swipe
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The player, the library to its right, and the screens that its swipes and buttons open. */
@Composable
fun RemoteApp(model: RemoteModel, ambient: Boolean, navigation: NavHostController = rememberSwipeDismissableNavController()) {
    val remote by model.now.collectAsState()
    // It backs the whole screen, blurred by its own size.
    // These are read inside the screens: the navigation keeps a screen as it was made, with the values of that moment.
    val upcoming = if (ambient || remote.peer != null || remote.onWatch) null else remote.playback.run { Triple(queuePosition, queueRevision, shuffle) }
    val cover = rememberBackdrop(model, remote.playback.art, 120.dp, upcoming)
    val seed = remember { derivedStateOf { cover.value?.seed } }
    val dimmed = rememberUpdatedState(ambient)
    // What a swipe to the right opens, the player, and the library.
    val pager = rememberPagerState(PLAYER) { 3 }
    val scope = rememberCoroutineScope()
    // The screen pulled over the player, and the way it came.
    var sheet by rememberSaveable { mutableStateOf<Swipe?>(null) }
    var fromTop by rememberSaveable { mutableStateOf(false) }
    var pulls by rememberSaveable { mutableIntStateOf(0) }

    fun toPlayer() {
        // Also a screen the menu led to goes back to the player itself, not to the menu over it.
        sheet = null
        navigation.popBackStack(HOME, false)
        scope.launch { pager.scrollToPage(PLAYER) }
    }
    /** A second tap while the screen is on its way must not open it twice. */
    fun go(route: String) {
        val here = navigation.currentBackStackEntry
        val shown = here?.destination?.route?.let { if (it.startsWith(SAVED)) it.replace("{key}", here.arguments?.getString("key").orEmpty()) else if ('{' in it) here.arguments?.run { "$BROWSE/${getString("page")}/${getString("title")}/${getString("query")}" } else it }
        if (shown != route) navigation.navigate(route)
    }
    fun browse(node: Node, title: String, query: String = "") = go(route(node, title, query))

    fun addTo(uri: String) = browse(Node.AddTo(uri), "Add to playlist")

    // The colors go inside each screen: a change of theme around the pager makes it drop the swipe under the finger.
    MaterialTheme {
        AppScaffold {
            SwipeDismissableNavHost(navigation, HOME) {
                composable(HOME) {
                    fun close() { sheet = null }
                    fun open(swipe: Swipe, top: Boolean) { fromTop = top; pulls++; sheet = swipe }
                    /** What a swipe opens, as a screen of its own: [over] the player, or else beside it, where a swipe to the left leads back. */
                    @Composable
                    fun Target(swipe: Swipe, over: Boolean, done: () -> Unit) = RemoteTheme(seed.value) {
                        fun back() { done(); toPlayer() }
                        // Rufin Connect doesn't tell another device's queue.
                        when (if (swipe == Swipe.Queue && remote.peer != null) Swipe.Menu else swipe) {
                            Swipe.Queue -> QueueScreen(model, remote.playing, over, ::back)
                            // Beside the player it has to be the page that is shown, not one that is still made or peeks in.
                            Swipe.Lyrics -> LyricsScreen(model, remote, cover.value?.image, dimmed.value) { over || pager.settledPage < PLAYER && pager.currentPage < PLAYER && sheet == null }
                            Swipe.Menu -> MoreScreen(model, remote, { go(QUEUE) }, { go(LYRICS) }, { go(DEVICES) }, { go(SETTINGS) }, ::addTo, ::back)
                            Swipe.Devices -> DevicesScreen(model, remote, { go(SAVED) }, ::back)
                        }
                    }
                    Box(Modifier.fillMaxSize()) {
                        val covered = sheet != null
                        Box(Modifier.fillMaxSize().hierarchicalFocusGroup(!covered).then(if (covered) Modifier.clearAndSetSemantics {} else Modifier)) {
                            Home(model, remote, cover.value?.image, seed.value, dimmed.value, pager, PlayerActions(
                                queue = { go(QUEUE) },
                                lyrics = { go(LYRICS) },
                                volume = { go(VOLUME) },
                                devices = { go(DEVICES) },
                                more = { go(MORE) },
                                up = { open(model.settings.swipeUp, false) },
                                down = { open(model.settings.swipeDown, true) },
                                library = { scope.launch { pager.animateScrollToPage(LIBRARY) } },
                            ), ::browse, { go(SAVED) }, { go(SETTINGS) }, ::toPlayer) { Target(model.settings.swipeRight, false) {} }
                        }
                        // It stays what it was while it slides away.
                        var last by remember { mutableStateOf(sheet ?: Swipe.Menu) }
                        sheet?.let { last = it }
                        // Each time from its beginning, also after a screen it led to went back to the player.
                        Sheet(covered, fromTop, ::close) { key(pulls) { Target(last, true, ::close) } }
                    }
                }
                composable(QUEUE) { RemoteTheme(seed.value) { QueueScreen(model, remote.playing, true, ::toPlayer) } }
                composable(LYRICS) { RemoteTheme(seed.value) { LyricsScreen(model, remote, cover.value?.image, dimmed.value) } }
                composable(DEVICES) { RemoteTheme(seed.value) { DevicesScreen(model, remote, { go(SAVED) }, ::toPlayer) } }
                composable(MORE) {
                    RemoteTheme(seed.value) { MoreScreen(model, remote, { go(QUEUE) }, { go(LYRICS) }, { go(DEVICES) }, { go(SETTINGS) }, ::addTo, ::toPlayer) }
                }
                composable(VOLUME) { RemoteTheme(seed.value) { VolumeScreen(model, remote) } }
                composable(SETTINGS) { RemoteTheme(seed.value) { SettingsScreen(model.settings) } }
                composable(SAVED) { RemoteTheme(seed.value) { SavedScreen(model) { go("$SAVED/$it") } } }
                composable("$SAVED/{key}") { entry ->
                    RemoteTheme(seed.value) { SavedListScreen(model, entry.arguments!!.getString("key")!!, { navigation.popBackStack() }, ::toPlayer) }
                }
                composable("$BROWSE/{page}/{title}/{query}") { entry ->
                    val arguments = entry.arguments!!
                    RemoteTheme(seed.value) {
                        BrowseScreen(model, remember(entry) { ViewModelProvider.create(entry, viewModelFactory { initializer { Shelf() } })[Shelf::class] }, page(arguments.getString("page")!!), text(arguments.getString("title")!!), text(arguments.getString("query")!!),
                            { node, title -> browse(node, title) }, { go("$SAVED/$it") }, ::toPlayer)
                    }
                }
            }
            Notice(model, seed)
        }
    }
}

@Composable
private fun Home(model: RemoteModel, remote: Remote, cover: ImageBitmap?, seed: Color?, ambient: Boolean, pager: PagerState,
    actions: PlayerActions, browse: (Node, String, String) -> Unit, saved: () -> Unit, settings: () -> Unit, played: () -> Unit, side: @Composable () -> Unit) {
    // A gap in the connection is common and short; what was known stays up for a moment.
    val lost by produceState(remote.state == null, remote.trouble == null, remote.state == null) {
        value = remote.state == null
        if (remote.trouble != null) { delay(PATIENCE); value = true }
    }
    val trouble = remote.trouble
    // What the watch plays itself needs no phone.
    if (lost && !remote.onWatch) return RemoteTheme(seed) { ScreenScaffold {
        if (trouble == null) Busy() else TroubleMessage(trouble, model::openOnPhone, saved.takeIf { model.saved.contents.value.lists.isNotEmpty() })
    } }
    // A drag to the library and back moves the pager too, but never shows the page on the other side.
    val seen by remember(pager) { derivedStateOf { pager.currentPage < PLAYER || pager.targetPage < PLAYER || (pager.currentPage == PLAYER && pager.currentPageOffsetFraction < -SLIVER) } }
    // Read while the library is out of view, so no cover changes under the finger. A dimmed screen needs none until it's lit again.
    val away = pager.settledPage != LIBRARY
    val album = remote.state?.playback?.run { album to title.isEmpty() }
    var readFor by remember { mutableStateOf<Any?>(null) }
    LaunchedEffect(away, album, ambient) {
        if (ambient) return@LaunchedEffect
        if (!away) { readFor = null; if (model.recent.isEmpty()) model.readRecent(); return@LaunchedEffect }
        if (readFor == album) return@LaunchedEffect
        model.readRecent()
        readFor = album
    }
    // The player and its cover come first.
    var settled by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(SETTLED); settled = true }
    HorizontalPagerScaffold(pager, pageIndicator = if (ambient) null else ({ androidx.wear.compose.material3.HorizontalPageIndicator(pager) })) {
        // The library is ready before the first swipe to it, which a watch would otherwise stutter or miss.
        HorizontalPager(pager, beyondViewportPageCount = if (settled) 1 else 0) { page ->
            AnimatedPage(page, pager) {
                RemoteTheme(seed, smooth = page == pager.currentPage) {
                    when (page) {
                        LIBRARY -> LibraryPage(model, { node, title -> browse(node, title, "") }, { browse(Node.Search, "Search", it) }, saved, settings, played)
                        PLAYER -> ScreenScaffold { PlayerPage(model, remote, cover, ambient, actions) }
                        // Only once it comes into view: lyrics keep the screen on and a queue reads from the phone.
                        else -> if (seen) side()
                    }
                }
            }
        }
    }
}

/** What an action did, for two seconds. */
@Composable
private fun Notice(model: RemoteModel, seed: State<Color?>) {
    var shown by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(model) { while (true) { shown = model.notice.receive(); delay(2_000); shown = null } }
    shown?.let { text -> RemoteTheme(seed.value) {
        Box(Modifier.fillMaxSize().padding(horizontal = 24.dp), Alignment.Center) {
            Text(text, Modifier.background(MaterialTheme.colorScheme.primaryContainer, CircleShape).padding(horizontal = 16.dp, vertical = 10.dp),
                color = MaterialTheme.colorScheme.onPrimaryContainer, textAlign = TextAlign.Center, maxLines = 3)
        }
    } }
}

/** What a page may stand off its place once a swipe has come to rest. */
private const val SLIVER = 0.01f

private const val LIBRARY = 2
private const val PLAYER = 1
private const val HOME = "home"
private const val QUEUE = "queue"
private const val LYRICS = "lyrics"
private const val VOLUME = "volume"
private const val DEVICES = "devices"
private const val MORE = "more"
private const val SETTINGS = "settings"
private const val SAVED = "saved"
private const val BROWSE = "browse"
private const val PATIENCE = 5_000L
private const val SETTLED = 500L

private fun code(bytes: ByteArray) = "=" + Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
private fun decode(text: String) = Base64.decode(text.drop(1), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
private fun text(code: String) = decode(code).decodeToString()
private fun page(code: String) = (Wire.request(decode(code)) as Request.Browse).node
internal fun route(node: Node, title: String, query: String) =
    "$BROWSE/${code(Wire.encode(Request.Browse(node)))}/${code(title.encodeToByteArray())}/${code(query.encodeToByteArray())}"
