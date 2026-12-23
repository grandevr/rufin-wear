package dev.rufinwear.wear

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit

/** What a swipe up on the player opens. */
enum class SwipeUp { Menu, Queue, Lyrics }

/** What the person chose on this watch. */
class Settings(context: Context) {
    private val file = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private var swipe by mutableStateOf(SwipeUp.entries.firstOrNull { it.name == file.getString(SWIPE_UP, null) } ?: SwipeUp.Menu)
    var swipeUp: SwipeUp
        get() = swipe
        set(value) { swipe = value; file.edit { putString(SWIPE_UP, value.name) } }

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
        private const val SWIPE_UP = "swipe-up"
        private const val LYRICS_AWAKE = "lyrics-awake"
        private const val SKIP = "skip-seconds"
    }
}
