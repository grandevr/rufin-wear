package dev.rufinwear.wear.ui

import android.graphics.Bitmap
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.scale
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.MaterialTheme

/** The amber of the app's icon, for covers without a color of their own and for no cover. */
private val Amber = Color(0xFFF6D9A8)

/** Colors the app after what plays, as Rufin and most players do. */
@Composable
fun RemoteTheme(seed: Color?, /** Off for what isn't in view: each step of the change draws all of it again. */ smooth: Boolean = true, content: @Composable () -> Unit) {
    val color by animateColorAsState(seed ?: Amber, if (smooth) tween(600) else snap(), label = "seed")
    val hsv = remember(color) { FloatArray(3).also { android.graphics.Color.colorToHSV(color.toArgb(), it) } }
    fun tone(saturation: Float, value: Float, turn: Float = 0f) = Color.hsv((hsv[0] + turn).mod(360f), saturation, value)
    MaterialTheme(remember(color) {
        ColorScheme(
            primary = tone(0.34f, 1f), primaryDim = tone(0.40f, 0.86f), onPrimary = tone(0.65f, 0.16f),
            primaryContainer = tone(0.50f, 0.34f), onPrimaryContainer = tone(0.16f, 1f),
            secondary = tone(0.20f, 0.90f), secondaryDim = tone(0.24f, 0.76f), onSecondary = tone(0.50f, 0.16f),
            secondaryContainer = tone(0.32f, 0.27f), onSecondaryContainer = tone(0.12f, 0.96f),
            tertiary = tone(0.30f, 0.96f, 45f), tertiaryDim = tone(0.34f, 0.80f, 45f), onTertiary = tone(0.6f, 0.16f, 45f),
            tertiaryContainer = tone(0.45f, 0.32f, 45f), onTertiaryContainer = tone(0.14f, 1f, 45f),
            surfaceContainerLow = tone(0.26f, 0.13f), surfaceContainer = tone(0.26f, 0.17f), surfaceContainerHigh = tone(0.26f, 0.23f),
            onSurface = tone(0.03f, 0.97f), onSurfaceVariant = tone(0.09f, 0.80f),
            outline = tone(0.12f, 0.58f), outlineVariant = tone(0.18f, 0.36f),
        )
    }, content = content)
}

/** The color a cover is remembered by: its hues averaged, the vivid ones counting most. */
fun ImageBitmap.seed(): Color? {
    val small = asAndroidBitmap().let { if (it.config == Bitmap.Config.HARDWARE) it.copy(Bitmap.Config.ARGB_8888, false) else it }.scale(16, 16)
    val hsv = FloatArray(3)
    var x = 0.0; var y = 0.0; var weight = 0.0
    for (row in 0 until 16) for (column in 0 until 16) {
        android.graphics.Color.colorToHSV(small.getPixel(column, row), hsv)
        val vivid = (hsv[1] * hsv[2]).toDouble()
        val angle = Math.toRadians(hsv[0].toDouble())
        x += Math.cos(angle) * vivid; y += Math.sin(angle) * vivid; weight += vivid
    }
    if (weight / 256 < 0.06) return null
    return Color.hsv(Math.toDegrees(Math.atan2(y, x)).mod(360.0).toFloat(), 0.5f, 0.9f)
}
