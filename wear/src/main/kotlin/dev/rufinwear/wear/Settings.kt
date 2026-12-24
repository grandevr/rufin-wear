package dev.rufinwear.wear

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import kotlin.reflect.KProperty

/** What a swipe on the player can open. A swipe to the left always opens the library, which leads to these settings. */
enum class Swipe { Queue, Lyrics, Menu, Devices }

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

    private var hide by mutableStateOf(file.getBoolean(HIDE_ICONS, false))

    /** Whether the player leaves out the buttons for what a swipe opens too. */
    var hideIcons: Boolean
        get() = hide
        set(value) { hide = value; file.edit { putBoolean(HIDE_ICONS, value) } }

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

    companion object {
        val SKIPS = listOf(5, 10, 15, 20, 30, 45, 60, 90, 120)
        private const val HIDE_ICONS = "hide-icons"
        private const val LYRICS_AWAKE = "lyrics-awake"
        private const val SKIP = "skip-seconds"
    }
}
