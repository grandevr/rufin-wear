package dev.rufinwear.wear

import android.graphics.Bitmap
import android.os.Looper
import dev.rufinwear.protocol.Problem
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class CoversTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val folder = File(RuntimeEnvironment.getApplication().cacheDir, "covers")
    private val picture = ByteArrayOutputStream().also { Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    @After fun close() = scope.cancel()

    private inner class Phone(private val old: Boolean = false) : PhoneLink {
        var broken = false
        val asked = CopyOnWriteArrayList<Request>()
        override suspend fun ask(request: Request): Reply {
            asked += request
            if (broken) return Reply.Failed(Problem.Failed, "Rufin answered 500")
            return when (request) {
                is Request.Art -> Reply.Image(if (request.key == "u:none") ByteArray(0) else picture)
                is Request.Arts -> if (old) Reply.Failed(Problem.Failed, "Update Rufin Wear on the phone and on the watch")
                    else Reply.Images(picture, listOf(picture.size), request.keys.map { if (it == "u:none") Reply.Images.NONE else 0 })
                else -> Reply.Done
            }
        }
        override suspend fun openOnPhone() = Unit
    }
    private fun covers(phone: PhoneLink, folder: File? = null) = Covers(phone, nothingSaved().saved, scope, folder)
    private fun <T> wait(vararg work: Deferred<T>): List<T> {
        // The storage is looked at in real time, before any of the watch's goes by.
        repeat(20) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        val end = System.currentTimeMillis() + 10_000
        while (work.any { !it.isCompleted } && System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20)); Thread.sleep(5) }
        return work.map { it.getCompleted() }
    }
    private fun Covers.all(vararg keys: String) = wait(*keys.map { scope.async { get(it, 96) } }.toTypedArray())

    @Test fun `the covers of a screen come together`() {
        val phone = Phone(); val covers = covers(phone)
        val got = covers.all("u:a", "u:b", "u:none", "u:c")
        assertEquals(listOf(true, true, false, true), got.map { it != null })
        assertEquals(1, phone.asked.size)
        assertNotNull(covers.atHand("u:a", 96))
        assertNull("one that is missing isn't asked for again at once", covers.all("u:none").single())
        assertEquals(1, phone.asked.size)
    }

    @Test fun `an older phone app sends them one by one`() {
        val phone = Phone(old = true); val covers = covers(phone)
        assertTrue(covers.all("u:a", "u:b", "u:c").all { it != null })
        assertTrue(covers.all("u:d", "u:e").all { it != null })
        assertEquals("asked for several only once", 1, phone.asked.count { it is Request.Arts })
        assertEquals(5, phone.asked.count { it is Request.Art })
    }

    @Test fun `covers that fail once still come together the next time`() {
        val phone = Phone().apply { broken = true }; val covers = covers(phone)
        assertTrue(covers.all("u:a", "u:b").all { it == null })
        phone.broken = false
        val before = phone.asked.size
        assertTrue(covers.all("u:c", "u:d", "u:e", "u:f", "u:g", "u:h").all { it != null })
        assertTrue("several are still asked for at once", phone.asked.drop(before).any { it is Request.Arts })
    }

    @Test fun `a cover is kept for the next start, but not one that changes with its list`() {
        val first = Phone()
        covers(first, folder).all("u:a", "p:mix")
        val end = System.currentTimeMillis() + 5_000
        while (folder.listFiles().orEmpty().none { it.name != "part" } && System.currentTimeMillis() < end) Thread.sleep(10)
        val second = Phone()
        assertTrue(covers(second, folder).all("u:a", "p:mix").all { it != null })
        assertEquals(listOf<Request>(Request.Art("p:mix", 96)), second.asked)
    }
}
