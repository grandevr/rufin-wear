package dev.rufinwear.wear

import android.content.Context
import androidx.core.content.edit
import androidx.wear.protolayout.ActionBuilders.AndroidActivity
import androidx.wear.protolayout.ActionBuilders.LaunchAction
import androidx.wear.protolayout.ActionBuilders.LoadAction
import androidx.wear.protolayout.ModifiersBuilders.Clickable

/** A tap on a tile that asks for the tile again. Each tile's buttons are named apart, so that quick presses on one tile all count. */
internal fun press(id: String): Clickable =
    Clickable.Builder().setId("$id#${System.currentTimeMillis()}").setOnClick(LoadAction.Builder().build()).build()

/** The button of a [press], once: the system may tell the last press again when it only wants the tile afresh. */
internal fun Context.pressed(id: String, tile: String): String {
    val now = System.currentTimeMillis()
    val seen = getSharedPreferences(tile, Context.MODE_PRIVATE)
    if (id.isEmpty() || (seen.getString("pressed", null) == id && now - seen.getLong("at", 0) !in 0..QUICK)) return ""
    seen.edit { putString("pressed", id); putLong("at", now) }
    return id.substringBefore('#')
}

internal fun Context.openApp(): Clickable = Clickable.Builder().setId("open").setOnClick(LaunchAction.Builder().setAndroidActivity(
    AndroidActivity.Builder().setPackageName(packageName).setClassName(MainActivity::class.java.name).build()).build()).build()

private const val QUICK = 5_000L
