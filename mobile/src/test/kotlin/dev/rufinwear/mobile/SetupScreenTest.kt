package dev.rufinwear.mobile

import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import org.junit.Assert.assertEquals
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
        var install by mutableStateOf<Install>(Install.Idle)
        var asked: Pair<String, String>? = null
        ui.setContent { MaterialTheme { SetupScreen(setup, watch, "1717", {}, {}, install) { code, address -> asked = code to address } } }
        ui.onNodeWithText("Turn on Rufin's Controller").assertIsDisplayed(); shot("controller")
        setup = Setup.Approve("835390")
        ui.onNodeWithText("835 390").assertIsDisplayed(); shot("approve")
        setup = Setup.Ready("Pixel")
        ui.onNodeWithText("Connected to Rufin").assertIsDisplayed()
        ui.onNodeWithText("No watch connected").assertIsDisplayed()
        watch = Watch.WithoutApp("Pixel Watch")
        ui.onNodeWithText("Rufin Wear isn't on your watch yet").assertIsDisplayed()
        ui.onNodeWithText("Pairing code").performScrollTo().performTextInput("12a34567")
        ui.onNodeWithText("Install").performScrollTo().performClick()
        assertEquals("123456" to "", asked); shot("without-app")
        install = Install.Working("Pairing…"); ui.onNodeWithText("Install").assertIsNotEnabled()
        install = Install.Failed("Pairing didn't work."); ui.onNodeWithText("Pairing didn't work.").performScrollTo().assertIsDisplayed(); shot("install-failed")
        install = Install.Idle
        watch = Watch.Ready("Pixel Watch")
        ui.onNodeWithText("Watch ready").assertIsDisplayed(); shot("ready")
        ui.onNodeWithText("Reinstall or update the watch app").performScrollTo().performClick()
        ui.onNodeWithText("Update").performScrollTo().assertIsDisplayed()
    }

    private fun shot(name: String) = File("build/screens").apply { mkdirs() }.resolve("$name.png").outputStream()
        .use { ui.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
}
