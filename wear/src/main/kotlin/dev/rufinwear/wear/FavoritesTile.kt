package dev.rufinwear.wear

import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.wear.protolayout.DeviceParametersBuilders.DeviceParameters
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.LayoutElementBuilders.Column
import androidx.wear.protolayout.LayoutElementBuilders.LayoutElement
import androidx.wear.protolayout.LayoutElementBuilders.Spacer
import androidx.wear.protolayout.ResourceBuilders.IMAGE_FORMAT_UNDEFINED
import androidx.wear.protolayout.ResourceBuilders.ImageResource
import androidx.wear.protolayout.ResourceBuilders.InlineImageResource
import androidx.wear.protolayout.ResourceBuilders.Resources
import androidx.wear.protolayout.TimelineBuilders.Timeline
import androidx.wear.protolayout.material3.ButtonDefaults.filledTonalButtonColors
import androidx.wear.protolayout.material3.MaterialScope
import androidx.wear.protolayout.material3.Typography
import androidx.wear.protolayout.material3.backgroundImage
import androidx.wear.protolayout.material3.button
import androidx.wear.protolayout.material3.buttonGroup
import androidx.wear.protolayout.material3.materialScope
import androidx.wear.protolayout.material3.primaryLayout
import androidx.wear.protolayout.material3.text
import androidx.wear.protolayout.material3.textEdgeButton
import androidx.wear.protolayout.modifiers.LayoutModifier
import androidx.wear.protolayout.modifiers.contentDescription
import androidx.wear.protolayout.modifiers.padding
import androidx.wear.protolayout.types.layoutString
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders.Tile
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.Row
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** Pinned albums and playlists that start with one tap. */
class FavoritesTile : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val link: PhoneLink by lazy { WearLink(applicationContext) }

    override fun onTileRequest(request: RequestBuilders.TileRequest): ListenableFuture<Tile> = CallbackToFutureAdapter.getFuture { answer ->
        scope.launch {
            val pins = Pins(applicationContext)
            val said = start(link, pins.rows, pressed(request.currentState.lastClickableId, "favorites-tile"))
            answer.set(Tile.Builder().setResourcesVersion(version(pins))
                // What it said about a tap is old news soon.
                .setFreshnessIntervalMillis(if (said == null) 0 else SAID)
                .setTileTimeline(Timeline.fromLayoutElement(layout(request.deviceConfiguration, pins, said))).build())
        }
        "favorites"
    }

    /** Plays the row [button] names and tells how that went; null when nothing was tapped. */
    internal suspend fun start(link: PhoneLink, rows: List<Row>, button: String): String? {
        val row = rows.firstOrNull { it.id == button } ?: return null
        return try {
            // The system waits ten seconds at most.
            withTimeout(8_000) { link.get(Request.Play(row.play!!)) }
            "Playing"
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            Trouble.NoAnswer.line()
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            failure.trouble().line()
        }
    }

    internal fun layout(device: DeviceParameters, pins: Pins, said: String? = null): LayoutElement = materialScope(this, device) {
        val rows = pins.rows
        primaryLayout(
            titleSlot = { text((said ?: "Favorites").layoutString, typography = Typography.TITLE_SMALL) },
            mainSlot = {
                if (rows.isEmpty()) text("Hold an album or playlist in the app to pin it here".layoutString, typography = Typography.BODY_MEDIUM, maxLines = 4)
                // One under the other while there is room for the names, then two by two.
                else Column.Builder().setWidth(expand()).setHeight(expand()).apply {
                    rows.chunked(if (rows.size <= 2) 1 else 2).forEachIndexed { index, line ->
                        if (index > 0) addContent(Spacer.Builder().setHeight(dp(4f)).build())
                        addContent(buttonGroup { line.forEach { row -> buttonGroupItem { pin(row, pins.coverOf(row) != null, small = line.size > 1) } } })
                    }
                }.build()
            },
            bottomSlot = if (rows.isEmpty()) ({ textEdgeButton(onClick = openApp()) { text("Open".layoutString) } }) else null,
        )
    }

    private fun MaterialScope.pin(row: Row, cover: Boolean, small: Boolean) = button(
        onClick = press(row.id), modifier = LayoutModifier.contentDescription("Play ${row.title}"), width = expand(), height = expand(),
        colors = filledTonalButtonColors(), backgroundContent = if (cover) ({ backgroundImage(row.id) }) else null,
        labelContent = { text(row.title.layoutString, typography = if (small) Typography.LABEL_SMALL else Typography.LABEL_MEDIUM, maxLines = if (small) 3 else 2) },
        contentPadding = padding(if (small) 4f else 12f),
    )

    override fun onTileResourcesRequest(request: RequestBuilders.ResourcesRequest): ListenableFuture<Resources> = CallbackToFutureAdapter.getFuture {
        it.set(resources(Pins(applicationContext))); "resources"
    }

    internal fun resources(pins: Pins): Resources = Resources.Builder().setVersion(version(pins)).apply {
        for (row in pins.rows) pins.coverOf(row)?.let { cover ->
            addIdToImageMapping(row.id, ImageResource.Builder().setInlineResource(
                InlineImageResource.Builder().setData(cover).setFormat(IMAGE_FORMAT_UNDEFINED).setWidthPx(COVER).setHeightPx(COVER).build()).build())
        }
    }.build()

    /** By the text, which names what it is: an album and a playlist with the same number have the same hash code. */
    internal val Row.id get() = "pin${play.toString().hashCode()}"
    private fun version(pins: Pins) = pins.rows.joinToString { it.id }.hashCode().toString()

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    companion object {
        /** How wide the covers are, in pixels. */
        const val COVER = 200
        private const val SAID = 10_000L
    }
}
