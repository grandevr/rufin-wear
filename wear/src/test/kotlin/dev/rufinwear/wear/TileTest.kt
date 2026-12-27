package dev.rufinwear.wear

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import androidx.wear.protolayout.DeviceParametersBuilders.DeviceParameters
import androidx.wear.protolayout.DeviceParametersBuilders.SCREEN_SHAPE_ROUND
import androidx.wear.protolayout.LayoutElementBuilders.Layout
import androidx.wear.protolayout.expression.VersionBuilders.VersionInfo
import androidx.wear.tiles.renderer.TileRenderer
import dev.rufinwear.protocol.Node
import dev.rufinwear.protocol.Playable
import dev.rufinwear.protocol.Playback
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.Row
import dev.rufinwear.protocol.Status
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w210dp-h210dp-round-watch-xhdpi")
class TileTest {
    private val service = Robolectric.buildService(PlayerTile::class.java).create().get()
    private val device = DeviceParameters.Builder().setScreenWidthDp(210).setScreenHeightDp(210).setScreenDensity(2f).setFontScale(1f)
        .setScreenShape(SCREEN_SHAPE_ROUND)
        .setRendererSchemaVersion(VersionInfo.Builder().setMajor(1).setMinor(500).build()).build()

    private fun render(name: String, playback: Playback?) = render(name, service.layout(device, playback), service.resources())

    private fun render(name: String, layout: androidx.wear.protolayout.LayoutElementBuilders.LayoutElement, resources: androidx.wear.protolayout.ResourceBuilders.Resources): View {
        val parent = FrameLayout(ApplicationProvider.getApplicationContext())
        val renderer = TileRenderer(ApplicationProvider.getApplicationContext(), { it.run() }, { })
        val inflated = renderer.inflateAsync(Layout.fromLayoutElement(layout), resources, parent)
        while (!inflated.isDone) shadowOf(android.os.Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
        val view = inflated.get()
        shadowOf(android.os.Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        val exact = MeasureSpec.makeMeasureSpec(420, MeasureSpec.EXACTLY)
        parent.measure(exact, exact); parent.layout(0, 0, 420, 420)
        val image = Bitmap.createBitmap(420, 420, Bitmap.Config.ARGB_8888).also { it.eraseColor(android.graphics.Color.BLACK); parent.draw(Canvas(it)) }
        File("build/screens").apply { mkdirs() }.resolve("$name-228.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return view
    }

    @Test fun `a press counts once, and quick presses all count`() {
        assertEquals("next", service.pressed("next#1"))
        assertEquals("next", service.pressed("next#1"))
        // As a minute later, when the system refreshes the tile and still tells the last press.
        service.getSharedPreferences("tile", 0).edit().putLong("at", System.currentTimeMillis() - 60_000).commit()
        assertEquals("", service.pressed("next#1"))
        assertEquals("next", service.pressed("next#2"))
        assertEquals("", service.pressed(""))
    }

    @Test fun `it answers whatever goes wrong`() = kotlinx.coroutines.runBlocking {
        fun link(failure: Exception) = object : PhoneLink {
            override suspend fun ask(request: dev.rufinwear.protocol.Request) = throw failure
            override suspend fun openOnPhone() = Unit
        }
        assertEquals(null to Trouble.NoPhone, service.load(link(TroubleException(Trouble.NoPhone)), "next"))
        assertEquals(null, service.load(link(IllegalStateException("odd")), "").first)
        assertEquals(null, service.load(link(kotlinx.coroutines.CancellationException("dropped")), "").first)
    }

    @Test fun `it shows what plays, and says when the phone is away`() {
        assertTrue(render("tile", Playback(Status.Playing, "Lantern Row", "Nadia Oyelaran")).height > 0)
        assertTrue(render("tile-away", null).height > 0)
    }

    @Test fun `the favorites tile shows what is pinned and plays it with one tap`() = kotlinx.coroutines.runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val tile = Robolectric.buildService(FavoritesTile::class.java).create().get()
        val pins = Pins(context)
        render("favorites-empty", tile.layout(device, pins), tile.resources(pins))
        fun cover(color: Int) = java.io.ByteArrayOutputStream().also { Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        for ((index, title) in listOf("Harbour Lights", "Evening walk", "Rooms Without Doors", "Zimní zahrada", "One too many").withIndex()) {
            pins.add(Row("$index", title, open = Node.Album(index.toLong()), play = Playable.Page(Node.Album(index.toLong()))), if (index == 1) null else cover(android.graphics.Color.HSVToColor(floatArrayOf(index * 80f, 0.6f, 0.7f))))
            if (index < Pins.MOST) render("favorites-${index + 1}", tile.layout(device, pins, "Playing".takeIf { index == 2 }), tile.resources(pins))
        }
        val rows = Pins(context).rows
        assertEquals(Pins.MOST, rows.size)
        val asked = mutableListOf<Request>()
        val link = object : PhoneLink {
            override suspend fun ask(request: Request): Reply { asked += request; return Reply.Done }
            override suspend fun openOnPhone() = Unit
        }
        assertEquals(null, tile.start(link, rows, "")); assertEquals(null, tile.start(link, rows, "gone")); assertTrue(asked.isEmpty())
        assertEquals("Playing", tile.start(link, rows, tile.run { rows[1].id }))
        assertEquals(listOf<Request>(Request.Play(Playable.Page(Node.Album(1)))), asked)
    }

    @Test fun `an album and a playlist with the same number are not taken for each other`() = kotlinx.coroutines.runBlocking {
        val tile = Robolectric.buildService(FavoritesTile::class.java).create().get()
        val pins = Pins(ApplicationProvider.getApplicationContext())
        val same = listOf(Node.Album(1), Node.Playlist(1), Node.Artist(1), Node.Genre(1))
        for (node in same) pins.add(Row("$node", "$node", open = node, play = Playable.Page(node)), node.toString().encodeToByteArray())
        val ids = pins.rows.map { tile.run { it.id } }
        assertEquals("each has its own button and cover", same.size, ids.toSet().size)
        assertEquals(ids.toSet(), tile.resources(pins).idToImageMapping.keys)
        for ((index, node) in same.withIndex()) {
            assertEquals("$node", pins.coverOf(pins.rows[index])!!.decodeToString())
            var asked: Request? = null
            val link = object : PhoneLink {
                override suspend fun ask(request: Request): Reply { asked = request; return Reply.Done }
                override suspend fun openOnPhone() = Unit
            }
            tile.start(link, pins.rows, ids[index])
            assertEquals(Request.Play(Playable.Page(node)), asked)
        }
    }

    @Test fun `it asks again when the song ends, and seldom while nothing plays`() {
        fun song(status: Status, at: Long, loading: Boolean = false) = service.freshFor(Playback(status, "Song", positionMs = at, durationMs = 200_000, loading = loading))
        assertEquals(101_000L, song(Status.Playing, 100_000))
        assertEquals("not at every moment near the end", 60_000L, song(Status.Playing, 199_000))
        assertEquals("someone may have skipped it", 180_000L, song(Status.Playing, 0))
        assertEquals(600_000L, song(Status.Paused, 100_000))
        assertEquals(60_000L, song(Status.Paused, 0, loading = true))
        assertEquals("the phone may be back soon", 60_000L, service.freshFor(null))
    }
}
