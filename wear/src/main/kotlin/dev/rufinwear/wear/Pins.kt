package dev.rufinwear.wear

import android.content.Context
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.wear.tiles.TileService
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Row
import dev.rufinwear.protocol.Wire
import java.io.File

/** What the person put on the Favorites tile, with the covers, so the tile shows without the phone. */
class Pins(private val context: Context) {
    private val file = context.getSharedPreferences("pins", Context.MODE_PRIVATE)
    private val covers = File(context.filesDir, "pins")

    var rows by mutableStateOf(read()); private set

    private fun read(): List<Row> = file.getString(ROWS, null)?.let { runCatching { (Wire.reply(Base64.decode(it, Base64.NO_WRAP)) as Reply.Page).rows }.getOrNull() }.orEmpty()

    fun holds(row: Row) = rows.any { it.play == row.play }
    val full get() = rows.size >= MOST

    fun add(row: Row, cover: ByteArray?) {
        if (holds(row) || full) return
        if (cover != null && cover.isNotEmpty()) cover(row).apply { parentFile!!.mkdirs() }.writeBytes(cover)
        save(rows + row.copy(section = null))
    }

    fun remove(row: Row) {
        cover(row).delete()
        save(rows.filter { it.play != row.play })
    }

    fun coverOf(row: Row): ByteArray? = cover(row).takeIf(File::exists)?.readBytes()

    private fun cover(row: Row) = File(covers, Integer.toHexString(row.play.toString().hashCode()))

    private fun save(changed: List<Row>) {
        rows = changed
        file.edit { putString(ROWS, Base64.encodeToString(Wire.encode(Reply.Page(changed, false)), Base64.NO_WRAP)) }
        // Without the tile on this watch there is nothing to update.
        runCatching { TileService.getUpdater(context).requestUpdate(FavoritesTile::class.java) }
    }

    companion object {
        const val MOST = 4
        private const val ROWS = "rows"
    }
}
