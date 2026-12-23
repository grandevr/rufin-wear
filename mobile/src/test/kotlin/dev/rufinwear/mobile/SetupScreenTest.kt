package dev.rufinwear.mobile

import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w400dp-h800dp-xhdpi", application = android.app.Application::class)
class SetupScreenTest {
    @get:Rule val ui = createComposeRule()

    @Test fun `each step says what to do`() {
        var watch by mutableStateOf<Watch>(Watch.None)
        var setup by mutableStateOf<Setup>(Setup.NoController)
        ui.setContent { MaterialTheme { SetupScreen(setup, watch, "1717", {}, {}, {}) } }
        ui.onNodeWithText("Turn on Rufin's Controller").assertIsDisplayed(); shot("controller")
        setup = Setup.Approve("835390")
        ui.onNodeWithText("835 390").assertIsDisplayed(); shot("approve")
        setup = Setup.Ready("Pixel")
        ui.onNodeWithText("Connected to Rufin").assertIsDisplayed()
        ui.onNodeWithText("No watch connected").assertIsDisplayed()
        watch = Watch.WithoutApp("Pixel Watch")
        ui.onNodeWithText("Rufin Wear isn't on your watch yet").assertIsDisplayed(); shot("without-app")
        watch = Watch.Ready("Pixel Watch")
        ui.onNodeWithText("Watch ready").assertIsDisplayed(); shot("ready")
    }

    private fun shot(name: String) = File("build/screens").apply { mkdirs() }.resolve("$name.png").outputStream()
        .use { ui.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
}
