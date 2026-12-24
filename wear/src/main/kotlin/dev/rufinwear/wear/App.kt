package dev.rufinwear.wear

import android.app.Application
import androidx.work.Configuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/** Holds what the screens and the work in the background share. */
class App : Application(), Configuration.Provider {
    val settings by lazy { Settings(this) }
    val saved by lazy { Saved(this, CoroutineScope(Dispatchers.IO)) }
    val saver by lazy { Saver(WearLink(this), saved, settings::quality, Wifi(this)) }
    val player by lazy { SessionPlayer(this, saved) }

    /** Starts it only once something is saved, and not with every start of the app or a tile. */
    override val workManagerConfiguration get() = Configuration.Builder().build()
}
