package dev.rufinwear.wear

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import dev.rufinwear.protocol.Quality
import kotlin.reflect.KProperty

/** What a swipe on the player can open. A swipe to the left always opens the library, which leads to these settings. */
enum class Swipe { Queue, Lyrics, Menu, Devices }

/** The buttons under the player. [Continue] is there only while another device is controlled, the last three only while none is. */
enum class Button { Devices, Lyrics, Volume, Queue, Menu, Continue, Favorite, Shuffle, Repeat }

/** What the person chose on this watch. */
class Settings(context: Context) {
    private val file = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private inner class Chosen(private val key: String, unchosen: Swipe) {
        private var value by mutableStateOf(Swipe.entries.firstOrNull { it.name == file.getString(key, null) } ?: unchosen)
        operator fun getValue(settings: Settings, property: KProperty<*>) = value
        operator fun setValue(settings: Settings, property: KProperty<*>, swipe: Swipe) { value = swipe; file.edit { putString(key, swipe.name) } }
    }

    var swipeUp by Chosen("swipe-up", Swipe.Queue)
    /** Kept under the name of the side it was on up to 0.6.1, so what was chosen there is still chosen. */
    var swipeRight by Chosen("swipe-left", Swipe.Lyrics)
    var swipeDown by Chosen("swipe-down", Swipe.Menu)

    private var hidden by mutableStateOf(readHidden())

    private fun readHidden(): Set<Button> {
        val stored = file.getStringSet(HIDDEN, null)
        if (stored != null) {
            // A button that is newer than what was chosen is as it is for everyone at first.
            val known = file.getStringSet(KNOWN, null) ?: FIRST
            return Button.entries.filter { if (it.name in known) it.name in stored else it in UNCHOSEN }.toSet()
        }
        // Up to 0.6.2 one switch hid the buttons for whatever a swipe opened.
        if (!file.getBoolean(HIDE_ICONS, false)) return UNCHOSEN
        val swiped = swiped()
        return UNCHOSEN + Button.entries.filter { button -> swiped.any { it.name == button.name } }
    }

    private fun swiped() = setOf(swipeUp, swipeRight, swipeDown)

    /** Whether the playback menu's button stays whatever was chosen: without a swipe to it, nothing else leads there. */
    val menuNeeded get() = Swipe.Menu !in swiped()

    fun shows(button: Button) = button !in hidden || (button == Button.Menu && menuNeeded)

    fun show(button: Button, shown: Boolean) {
        hidden = if (shown) hidden - button else hidden + button
        file.edit {
            putStringSet(HIDDEN, hidden.map { it.name }.toSet())
            putStringSet(KNOWN, Button.entries.map { it.name }.toSet())
        }
    }

    private var skip by mutableIntStateOf(file.getInt(SKIP, 20))

    /** How far holding a skip button moves, in seconds. */
    var skipSeconds: Int
        get() = skip
        set(value) { skip = value; file.edit { putInt(SKIP, value) } }

    private var awake by mutableStateOf(file.getBoolean(LYRICS_AWAKE, true))

    /** Whether the screen stays on while lyrics move along. */
    var lyricsAwake: Boolean
        get() = awake
        set(value) { awake = value; file.edit { putBoolean(LYRICS_AWAKE, value) } }

    private var sound by mutableStateOf(Quality.entries.firstOrNull { it.name == file.getString(QUALITY, null) } ?: Quality.Standard)

    /** How songs are saved to the watch from now on. */
    var quality: Quality
        get() = sound
        set(value) { sound = value; file.edit { putString(QUALITY, value.name) } }

    companion object {
        val SKIPS = listOf(5, 10, 15, 20, 30, 45, 60, 90, 120)
        private val UNCHOSEN = setOf(Button.Lyrics, Button.Queue, Button.Favorite, Button.Repeat)
        /** The buttons there were up to 0.9.4, which didn't keep [KNOWN]. */
        private val FIRST = setOf("Devices", "Lyrics", "Volume", "Queue", "Menu", "Continue")
        private const val HIDE_ICONS = "hide-icons"
        private const val HIDDEN = "hidden-buttons"
        private const val KNOWN = "known-buttons"
        private const val LYRICS_AWAKE = "lyrics-awake"
        private const val QUALITY = "quality"
        private const val SKIP = "skip-seconds"
    }
}
