package dev.rufinwear.wear

import android.os.SystemClock
import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.wear.protolayout.DeviceParametersBuilders.DeviceParameters
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.LayoutElementBuilders.LayoutElement
import androidx.wear.protolayout.ResourceBuilders.AndroidImageResourceByResId
import androidx.wear.protolayout.ResourceBuilders.ImageResource
import androidx.wear.protolayout.ResourceBuilders.Resources
import androidx.wear.protolayout.TimelineBuilders.Timeline
import androidx.wear.protolayout.material3.ButtonDefaults.filledTonalButtonColors
import androidx.wear.protolayout.material3.Typography
import androidx.wear.protolayout.material3.buttonGroup
import androidx.wear.protolayout.material3.icon
import androidx.wear.protolayout.material3.iconButton
import androidx.wear.protolayout.material3.materialScope
import androidx.wear.protolayout.material3.primaryLayout
import androidx.wear.protolayout.material3.text
import androidx.wear.protolayout.material3.textEdgeButton
import androidx.wear.protolayout.modifiers.LayoutModifier
import androidx.wear.protolayout.modifiers.contentDescription
import androidx.wear.protolayout.types.layoutString
import androidx.wear.tiles.EventBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders.Tile
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture
import dev.rufinwear.protocol.Command
import dev.rufinwear.protocol.Playback
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.Status
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The phone's playback one swipe from the watch face. */
class PlayerTile : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val link: PhoneLink by lazy { WearLink(applicationContext) }

    override fun onTileRequest(request: RequestBuilders.TileRequest): ListenableFuture<Tile> = CallbackToFutureAdapter.getFuture { answer ->
        scope.launch {
            val (playback, trouble) = load(link, pressed(request.currentState.lastClickableId))
            answeredAt = SystemClock.elapsedRealtime()
            answer.set(Tile.Builder().setResourcesVersion(RESOURCES).setFreshnessIntervalMillis(freshFor(playback))
                .setTileTimeline(Timeline.fromLayoutElement(layout(request.deviceConfiguration, playback, trouble))).build())
        }
        "tile"
    }

    /** Every look at the phone wakes both, so it is asked again when the song ends, or when the tile comes into view. */
    internal fun freshFor(playback: Playback?): Long = when {
        playback == null -> FRESH
        playback.status != Status.Playing || playback.loading -> if (playback.loading) FRESH else STANDS
        playback.durationMs <= 0 -> LONGEST
        else -> (playback.durationMs - playback.positionMs + 1_000).coerceIn(FRESH, LONGEST)
    }

    @Deprecated("Tiles tells it later with its successor, which is too late to look at the phone.")
    override fun onTileEnterEvent(requestParams: EventBuilders.TileEnterEvent) {
        // The system may have asked for it just now by itself.
        if (SystemClock.elapsedRealtime() - answeredAt > JUST_NOW) getUpdater(this).requestUpdate(PlayerTile::class.java)
    }

    /** What plays after [button], or why that is not known. It always answers: a tile without one stays blank. */
    internal suspend fun load(link: PhoneLink, button: String): Pair<Playback?, Trouble> = try {
        // The system waits ten seconds at most.
        withTimeoutOrNull(8_000) { read(link, button) } to Trouble.NoAnswer
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        null to failure.trouble()
    }

    internal fun pressed(id: String): String = pressed(id, "tile")

    private suspend fun read(link: PhoneLink, clicked: String): Playback {
        val command = when (clicked) { TOGGLE -> Command.PlayPause; NEXT -> Command.Next; PREVIOUS -> Command.Previous; else -> null }
        val before = (link.get(Request.Watch()) as Reply.Current).state
        if (command == null) return before.playback
        link.get(Request.Do(command))
        return (link.get(Request.Watch(before.revision, 1_500)) as Reply.Current).state.playback
    }

    internal fun layout(device: DeviceParameters, playback: Playback?, trouble: Trouble = Trouble.NoPhone): LayoutElement = materialScope(this, device) {
        val nothing = playback == null || playback.title.isEmpty()
        primaryLayout(
            titleSlot = { text((if (playback == null) "Rufin" else playback.title.ifEmpty { "Nothing playing" }).layoutString, typography = Typography.TITLE_SMALL) },
            mainSlot = {
                if (nothing) text((if (playback == null) trouble.line() else "Pick something to play").layoutString, maxLines = 2)
                else buttonGroup {
                    buttonGroupItem { button(PREVIOUS, "Previous") }
                    buttonGroupItem { button(TOGGLE, if (playback.status == Status.Playing) "Pause" else "Play", if (playback.status == Status.Playing) PAUSE else TOGGLE) }
                    buttonGroupItem { button(NEXT, "Next") }
                }
            },
            bottomSlot = { textEdgeButton(onClick = openApp()) { text("Open".layoutString) } },
        )
    }

    private fun androidx.wear.protolayout.material3.MaterialScope.button(id: String, label: String, image: String = id) = iconButton(
        onClick = press(id),
        modifier = LayoutModifier.contentDescription(label), width = expand(), height = expand(),
        colors = filledTonalButtonColors(), iconContent = { icon(image) },
    )

    override fun onTileResourcesRequest(request: RequestBuilders.ResourcesRequest): ListenableFuture<Resources> = CallbackToFutureAdapter.getFuture {
        it.set(resources()); "resources"
    }

    internal fun resources(): Resources = Resources.Builder().setVersion(RESOURCES).apply {
        for ((id, image) in listOf(TOGGLE to R.drawable.tile_play, PAUSE to R.drawable.tile_pause, NEXT to R.drawable.tile_next, PREVIOUS to R.drawable.tile_previous)) {
            addIdToImageMapping(id, ImageResource.Builder().setAndroidResourceByResId(AndroidImageResourceByResId.Builder().setResourceId(image).build()).build())
        }
    }.build()

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private companion object {
        const val RESOURCES = "1"
        const val FRESH = 60_000L
        const val LONGEST = 180_000L
        const val STANDS = 600_000L
        const val JUST_NOW = 5_000L
        /** Outlives the service, which the system ends after each answer. */
        @Volatile var answeredAt = -JUST_NOW
        const val TOGGLE = "play"
        const val PAUSE = "pause"
        const val NEXT = "next"
        const val PREVIOUS = "previous"
    }
}
