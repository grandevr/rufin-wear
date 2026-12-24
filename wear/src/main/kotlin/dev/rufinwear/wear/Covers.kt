package dev.rufinwear.wear

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.LruCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.Wire
import dev.rufinwear.wear.ui.seed
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The covers the screens show: from memory, from the watch's storage, or from the phone, several in one message. Those
 * a quick scroll leaves behind before their turn are not asked for. Called from the main thread, where [scope] runs too.
 */
class Covers(private val link: PhoneLink, private val saved: Saved, private val scope: CoroutineScope, private val folder: File?) {
    private val memory = object : LruCache<String, ImageBitmap>(MEMORY) {
        override fun sizeOf(key: String, image: ImageBitmap) = image.asAndroidBitmap().allocationByteCount
    }
    private val seeds = LruCache<String, Seed>(48)

    /** The color of a cover, which some have none of. */
    class Seed(val color: Color?)

    /** Until when the covers that the phone doesn't have are not asked for again. Rufin may get them from a server meanwhile. */
    private val missing = HashMap<String, Long>()

    private class Wanted(val id: String, val key: String, val size: Int) {
        val image = CompletableDeferred<ImageBitmap?>()
        var waiting = 0
        var asked = false
        var failed = 0
        var later = 0
    }

    /** What is on its way, the newest last. */
    private val wanted = LinkedHashMap<String, Wanted>()
    private var messages = 0
    private var gathering = false
    /** A phone app from before 0.8.1 sends covers one by one. */
    private var together = true

    fun atHand(key: String, size: Int): ImageBitmap? = memory[id(key, size)]

    /** The cover [key] about [size] pixels wide, or null when there is none. One that fails to come is asked for again. */
    suspend fun get(key: String, size: Int): ImageBitmap? {
        val id = id(key, size)
        memory[id]?.let { return it }
        if ((missing[id] ?: 0) > SystemClock.elapsedRealtime()) return null
        var old = false
        withContext(Dispatchers.IO) {
            val kept = saved.cover(key) ?: file(key, id)?.takeIf { it.exists() }?.let { file ->
                old = System.currentTimeMillis() - file.lastModified() !in 0..FRESH
                try { file.readBytes() } catch (_: IOException) { null }
            }
            kept?.let { decode(it, size) }
        }?.let { found ->
            memory.put(id, found)
            if (old) scope.launch { fetch(id, key, size) }
            return found
        }
        return fetch(id, key, size)
    }

    /** The color [image], the cover [key], is remembered by. The same for all its sizes, so it doesn't change as a finer one comes. */
    suspend fun seed(key: String, image: ImageBitmap): Color? =
        (seeds[key] ?: withContext(Dispatchers.Default) { Seed(image.seed()) }.let { found -> seeds[key] ?: found.also { seeds.put(key, it) } }).color

    fun seedAtHand(key: String): Seed? = seeds[key]

    private suspend fun fetch(id: String, key: String, size: Int): ImageBitmap? {
        val cover = wanted.getOrPut(id) { Wanted(id, key, size) }
        cover.waiting++
        gather()
        try { return cover.image.await() } finally {
            if (--cover.waiting == 0 && !cover.asked && wanted[id] === cover) wanted.remove(id)
        }
    }

    /** Waits for the other covers of the same screen, for less than a frame. */
    private fun gather() {
        if (gathering) return
        gathering = true
        scope.launch { delay(GATHER); gathering = false; ask() }
    }

    private fun ask() {
        while (messages < MESSAGES) {
            // What came into view last is what is looked at.
            val next = wanted.values.filter { !it.asked }.ifEmpty { return }.asReversed()
            val few = next.filter { it.size == next.first().size }.take(if (together) MOST else 1)
            few.forEach { it.asked = true }
            messages++
            scope.launch {
                try { ask(few) } finally { messages-- }
                ask()
            }
        }
    }

    private suspend fun ask(few: List<Wanted>) {
        val size = few.first().size
        try {
            if (few.size == 1) return done(few.single(), (link.get(Request.Art(few.single().key, size)) as Reply.Image).bytes)
            val reply = link.ask(Request.Arts(few.map { it.key }, size))
            if (reply !is Reply.Images) {
                // Any other failure is about these covers, and not about asking for several.
                if (reply is Reply.Failed && reply.message != Wire.OUTDATED) throw TroubleException(Trouble.Rufin(reply.problem, reply.message))
                together = false
                return few.forEach { it.asked = false }
            }
            few.forEachIndexed { index, cover ->
                when (val at = reply.of.getOrElse(index) { Reply.Images.LATER }) {
                    Reply.Images.LATER -> if (++cover.later < LATER) again(cover) else finish(cover, null)
                    Reply.Images.NONE -> done(cover, ByteArray(0))
                    else -> done(cover, reply.image(at))
                }
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            val left = few.filter { !it.image.isCompleted }
            left.filter { ++it.failed == TRIES }.forEach { finish(it, null) }
            val more = left.filter { !it.image.isCompleted }
            if (more.isNotEmpty()) scope.launch { delay(RETRY); more.forEach(::again); ask() }
        }
    }

    private fun again(cover: Wanted) {
        cover.asked = false
        if (cover.waiting == 0 && wanted[cover.id] === cover) wanted.remove(cover.id)
    }

    private fun finish(cover: Wanted, image: ImageBitmap?) {
        if (wanted[cover.id] === cover) wanted.remove(cover.id)
        cover.image.complete(image)
    }

    private suspend fun done(cover: Wanted, bytes: ByteArray) {
        val image = if (bytes.isEmpty()) null else withContext(Dispatchers.Default) { decode(bytes, cover.size) }
        if (image == null) missing[cover.id] = SystemClock.elapsedRealtime() + MISSING else {
            memory.put(cover.id, image)
            missing.remove(cover.id)
            file(cover.key, cover.id)?.let { file -> scope.launch(Dispatchers.IO) { keep(file, bytes) } }
        }
        finish(cover, image)
    }

    private fun decode(bytes: ByteArray, size: Int): ImageBitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        options.inJustDecodeBounds = false
        // No more of it than shows.
        options.inSampleSize = 1
        while (minOf(options.outWidth, options.outHeight) / (options.inSampleSize * 2) >= size) options.inSampleSize *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.apply { prepareToDraw() }?.asImageBitmap()
    }

    private fun id(key: String, size: Int) = "$size $key"

    /** Where a cover is kept. Those of playlists and genres change with what is in them, and are not. */
    private fun file(key: String, id: String): File? = if (folder == null || !key.startsWith("u:")) null
        else File(folder, MessageDigest.getInstance("SHA-256").digest(id.encodeToByteArray()).take(16).joinToString("") { "%02x".format(it) })

    @Synchronized
    private fun keep(file: File, bytes: ByteArray) = try {
        val folder = file.parentFile!!
        folder.mkdirs()
        // Never half of one, should the app end here.
        val part = File(folder, "part")
        part.writeBytes(bytes)
        part.renameTo(file)
        if (kept++ % 50 == 0) folder.listFiles().orEmpty().takeIf { it.size > FILES }?.sortedBy { it.lastModified() }?.dropLast(FILES * 3 / 4)?.forEach { it.delete() }
        Unit
    } catch (_: IOException) { /* Without room, the phone is asked again. */ }

    private var kept = 0

    private companion object {
        /** In bytes. */
        const val MEMORY = 8_000_000
        const val FILES = 800
        const val FRESH = 86_400_000L
        const val MISSING = 60_000L
        const val GATHER = 10L
        const val MOST = 8
        const val MESSAGES = 3
        const val TRIES = 3
        const val LATER = 20
        const val RETRY = 2_000L
    }
}
