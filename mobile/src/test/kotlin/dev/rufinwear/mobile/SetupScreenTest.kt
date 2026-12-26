package dev.rufinwear.mobile

import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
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
import dev.rufinwear.relay.MusicKind
import dev.rufinwear.relay.MusicSource
import dev.rufinwear.relay.ShareAccess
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
        ui.setContent { MaterialTheme { SetupScreen(setup, watch, "1717", {}, {}, install, { code, address -> asked = code to address }) } }
        ui.onNodeWithText("Turn on Rufin's Controller").assertIsDisplayed(); shot("controller")
        setup = Setup.Approve("835390")
        ui.onNodeWithText("835 390").assertIsDisplayed(); shot("approve")
        setup = Setup.Ready("Pixel")
        ui.onNodeWithText("Connected to Rufin").assertIsDisplayed()
        ui.onNodeWithText("No watch connected").assertIsDisplayed()
        watch = Watch.WithoutApp("Pixel Watch")
        ui.onNodeWithText("Rufin Wear isn't on your watch yet").assertIsDisplayed()
        ui.onNodeWithText("Pairing code").assertDoesNotExist()
        ui.onNodeWithText("IP address and port").assertDoesNotExist(); shot("without-app")
        ui.onNodeWithText("Install").performScrollTo().performClick()
        assertEquals("" to "", asked)
        install = Install.Working("Looking for your watch…"); ui.onNodeWithText("Install").assertIsNotEnabled()

        install = Install.Asks(Need.Code)
        ui.onNodeWithText("Pair and install").performScrollTo().assertIsNotEnabled(); shot("install-code")
        ui.onNodeWithText("IP address and port").assertDoesNotExist()
        ui.onNodeWithText("Pairing code").performScrollTo().performTextInput("12a34567")
        ui.onNodeWithText("Pair and install").performScrollTo().performClick()
        assertEquals("123456" to "", asked)
        // The code stays while it may still be good, and goes once it is used up.
        install = Install.Working("Looking for your watch…"); ui.onNodeWithText("123456").assertExists()
        install = Install.Asks(Need.CodeAndAddress, "Not found.", fresh = false)
        ui.onNodeWithText("123456").assertExists()
        ui.onNodeWithText("IP address and port").performScrollTo().performTextInput("192.168.1.20:41447")
        ui.onNodeWithText("Pair and install").performScrollTo().performClick(); shot("install-code-address")
        assertEquals("123456" to "192.168.1.20:41447", asked)
        install = Install.Asks(Need.Restart)
        ui.onNodeWithText("IP address and port").assertDoesNotExist()
        ui.onNodeWithText("Try again").performScrollTo().assertIsDisplayed(); shot("install-restart")
        ui.onNodeWithText("Pairing code").assertDoesNotExist()
        install = Install.Asks(Need.Watch)
        ui.onNodeWithText("Pairing code").assertDoesNotExist()
        ui.onNodeWithText("IP address and port").assertDoesNotExist()
        ui.onNodeWithText("Try again").performScrollTo().performClick(); shot("install-watch")
        assertEquals("" to "", asked)
        ui.onNodeWithText("Pair with a code").performScrollTo().performClick()
        ui.onNodeWithText("Pairing code").assertExists(); shot("install-pair-unfound")
        ui.onNodeWithText("IP address and port").assertExists()
        ui.onNodeWithText("Already paired? Try without a code").performScrollTo().performClick()
        ui.onNodeWithText("Pairing code").assertDoesNotExist()
        install = Install.Working("Looking for your watch…"); ui.waitForIdle()
        install = Install.Asks(Need.Watch)
        ui.onNodeWithText("Type the watch's address").performScrollTo().performClick()
        ui.onNodeWithText("IP address and port").assertExists()
        install = Install.Asks(Need.Address, "Couldn't find your watch.", fresh = false)
        ui.onNodeWithText("Couldn't find your watch.").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Try again").performScrollTo().performClick(); shot("install-address")
        assertEquals("" to "", asked)
        ui.onNodeWithText("Enter a pairing code").performScrollTo().performClick()
        ui.onNodeWithText("Pairing code").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Pair and install").assertExists()
        install = Install.Failed("Your watch is out of storage."); ui.onNodeWithText("Your watch is out of storage.").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("IP address and port").assertDoesNotExist()
        install = Install.Done; ui.onNodeWithText("Install again").performScrollTo().assertIsDisplayed(); shot("install-done")
        install = Install.Idle
        watch = Watch.Ready("Pixel Watch")
        ui.onNodeWithText("Watch ready").assertIsDisplayed(); shot("ready")
        ui.onNodeWithText("Reinstall or update the watch app").performScrollTo().performClick()
        ui.onNodeWithText("Update").performScrollTo().assertIsDisplayed()
    }

    @Test fun `a newer version is offered, the phone app first`() {
        var watch by mutableStateOf<Watch>(Watch.Ready("Pixel Watch", WatchApp.Same))
        var update by mutableStateOf<Update>(Update.Current)
        var tapped = 0
        ui.setContent { MaterialTheme { SetupScreen(Setup.Ready("Pixel"), watch, "1717", {}, {}, version = "0.6.0", update = update, onUpdate = { tapped++ }) } }
        ui.onNodeWithText("You have the latest version.").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Phone app: 0.6.0\nWatch app: 0.6.0").assertIsDisplayed(); shot("updates-current")
        ui.onNodeWithText("Check for updates").performScrollTo().performClick()
        assertEquals(1, tapped)

        // Updating the watch app to a version about to be replaced would be work for nothing.
        watch = Watch.Ready("Pixel Watch", WatchApp.Older)
        ui.onNodeWithText("Update the watch app").assertExists()
        val release = Release("0.7.0", Download("", 1, null))
        update = Update.Available(release)
        ui.onNodeWithText("Rufin Wear 0.7.0 is available").assertIsDisplayed()
        ui.onNodeWithText("Update the watch app").assertDoesNotExist(); shot("updates-available")
        ui.onNodeWithText("Update phone app").performClick()
        assertEquals(2, tapped)
        update = Update.Loading(release, 40); ui.onNodeWithText("Downloading… 40%").assertIsDisplayed()
        update = Update.Loaded(release, File("x")); ui.onNodeWithText("Install").assertIsDisplayed()
        update = Update.Available(release, "The download was damaged. Try again."); ui.onNodeWithText("The download was damaged. Try again.").assertIsDisplayed()
        update = Update.Available(Release("0.7.0", null)); ui.onNodeWithText("Open download page").assertIsDisplayed()
        update = Update.NotChecked; ui.onNodeWithText("Couldn't check for updates. Try again later.").performScrollTo().assertIsDisplayed()
    }

    private val home = MusicSource("id", "Home", "https://music.example", "ada", MusicKind.Navidrome)

    @Test fun `the cards keep their places`() {
        var setup by mutableStateOf<Setup>(Setup.Checking)
        var watch by mutableStateOf<Watch>(Watch.Checking)
        var update by mutableStateOf<Update>(Update.Checking)
        var music by mutableStateOf<Music>(Music.Unknown)
        ui.setContent { MaterialTheme { SetupScreen(setup, watch, "1717", {}, {}, version = "0.9.0", update = update, music = music) } }
        fun top(text: String) = ui.onNodeWithText(text, substring = true).fetchSemanticsNode().positionInRoot.y
        fun tops(vararg texts: String) = texts.map(::top).also { assertEquals("in this order", it.sorted(), it) }
        val first = tops("Phone app: 0.9.0", "Looking for Rufin…", "Looking for your watch…", "Listen without your phone", "Install the watch app")
        shot("cards-loading")
        setup = Setup.Ready("Pixel"); watch = Watch.Ready("Pixel Watch", WatchApp.Same); update = Update.Current
        assertEquals("nothing moves once all is found", first.take(4), tops("Phone app: 0.9.0", "Connected to Rufin", "Watch ready", "Listen without your phone"))
        music = Music.SignedIn(home, "ada"); shot("cards-ready")
        val ready = tops("Phone app: 0.9.0", "Connected to Rufin", "Watch ready", "Listen without your phone", "Reinstall or update the watch app")
        update = Update.Checking
        assertEquals("nor while it checks for updates", ready, tops("Phone app: 0.9.0", "Connected to Rufin", "Watch ready", "Listen without your phone", "Reinstall or update the watch app"))
        update = Update.Available(Release("1.0.0", null)); shot("cards-update")
        assertEquals("nor when there is one", ready, tops("Phone app: 0.9.0", "Connected to Rufin", "Watch ready", "Listen without your phone", "Reinstall or update the watch app"))
        setup = Setup.NoController
        tops("Phone app: 0.9.0", "Turn on Rufin's Controller", "Watch ready", "Listen without your phone")
    }

    @Test fun `each kind of source is asked for no more than it needs`() {
        var source by mutableStateOf(home.copy(kind = MusicKind.Plex, name = "Plex"))
        var asked = 0
        ui.setContent { MaterialTheme { SetupScreen(Setup.Ready("Pixel"), Watch.Ready("Pixel Watch"), "1717", {}, {}, music = Music.SignedOut(source), onSignIn = { _, _, _ -> asked++ }) } }
        ui.onNodeWithText("Turn on").performScrollTo().performClick(); shot("music-plex")
        source = home.copy(kind = MusicKind.Local, name = "Local")
        ui.onNodeWithText("Allow access").performScrollTo().performClick(); shot("music-phone")
        source = home.copy(id = "nas", kind = MusicKind.Smb, name = "NAS", address = "smb://nas/Music", access = ShareAccess(way = ShareAccess.ANONYMOUS))
        ui.onNodeWithText("Turn on").performScrollTo().performClick()
        assertEquals(3, asked)
        source = source.copy(access = ShareAccess())
        ui.onNodeWithText("Set up").performScrollTo().performClick()
        ui.onNodeWithText("Share address").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Sign in").performScrollTo().assertIsNotEnabled(); shot("music-share")
        source = home.copy(id = "jf", kind = MusicKind.Jellyfin, name = "Jellyfin")
        ui.onNodeWithText("Set up").performScrollTo().performClick()
        ui.onNodeWithText("Sign in").performScrollTo().assertIsEnabled()
    }

    @Test fun `the music server is signed in to from the form that Rufin filled in`() {
        var music by mutableStateOf<Music>(Music.SignedOut(home))
        var signing by mutableStateOf<SigningIn>(SigningIn.Idle)
        var typed: List<String>? = null
        ui.setContent { MaterialTheme { SetupScreen(Setup.Ready("Pixel"), Watch.Ready("Pixel Watch"), "1717", {}, {}, music = music, signing = signing,
            onSignIn = { address, user, password -> typed = listOf(address, user, password) }) } }
        ui.onNodeWithText("Set up").performScrollTo().performClick()
        ui.onNodeWithText("Sign in").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithText("Password").performScrollTo().performTextInput("secret")
        ui.onNodeWithText("Sign in").performScrollTo().performClick()
        assertEquals(listOf("https://music.example", "ada", "secret"), typed)
        signing = SigningIn.Failed("Wrong username or password.")
        ui.onNodeWithText("Wrong username or password.").performScrollTo().assertIsDisplayed(); shot("music-sign-in")
        music = Music.SignedIn(home, "ada"); signing = SigningIn.Idle
        ui.onNodeWithText("Sign out").performScrollTo().assertIsDisplayed(); shot("music-signed-in")
    }

    private fun shot(name: String) = File("build/screens").apply { mkdirs() }.resolve("$name.png").outputStream()
        .use { ui.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
}
