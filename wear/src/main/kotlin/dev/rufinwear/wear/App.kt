package dev.rufinwear.wear

import android.app.Application

/** Holds what the screens and the work in the background share. */
class App : Application() {
    val settings by lazy { Settings(this) }
    val saved by lazy { Saved(this) }
    val saver by lazy { Saver(WearLink(this), saved, settings::quality, Wifi(this)) }
    val player by lazy { SessionPlayer(this, saved) }
}
