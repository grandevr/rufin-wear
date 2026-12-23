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
import dev.rufinwear.protocol.Playback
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

    private fun render(name: String, playback: Playback?): View {
        val parent = FrameLayout(ApplicationProvider.getApplicationContext())
        val renderer = TileRenderer(ApplicationProvider.getApplicationContext(), { it.run() }, { })
        val inflated = renderer.inflateAsync(Layout.fromLayoutElement(service.layout(device, playback)), service.resources(), parent)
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
}
