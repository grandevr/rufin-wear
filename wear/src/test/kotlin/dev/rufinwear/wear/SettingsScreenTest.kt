package dev.rufinwear.wear

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import dev.rufinwear.wear.ui.RemoteTheme
import dev.rufinwear.wear.ui.SettingsScreen
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The settings' last line on a small round screen, which is saved to build/screens. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w192dp-h192dp-small-notlong-round-watch-xhdpi")
class SettingsScreenTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun `the version is at the end`() {
        val app = RuntimeEnvironment.getApplication()
        val version = app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
        assertTrue(version.isNotEmpty())
        ui.setContent { RemoteTheme(null) { SettingsScreen(Settings(app)) } }
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Rufin Wear $version"))
        ui.onAllNodes(isRoot()).onFirst().performTouchInput { swipeUp() }
        ui.waitForIdle()
        ui.onNodeWithText("Rufin Wear $version").assertIsDisplayed()
        val view = (ui.onAllNodes(isRoot()).onFirst().fetchSemanticsNode().root as ViewRootForTest).view
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        ui.runOnUiThread { view.draw(Canvas(image)) }
        File("build/screens").apply { mkdirs() }.resolve("settings-version.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
