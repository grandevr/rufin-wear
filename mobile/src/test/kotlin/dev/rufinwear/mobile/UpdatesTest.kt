package dev.rufinwear.mobile

import android.app.Application
import android.content.Intent
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Against a stand-in for GitHub on this computer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class UpdatesTest {
    private val app = ByteArray(200_000) { it.toByte() }
    private var status = 200
    private var answer = ""
    private var asked = 0
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/latest") { call ->
            asked++
            call.sendResponseHeaders(status, 0); call.responseBody.use { it.write(answer.toByteArray()) }
        }
        createContext("/app") { call -> call.sendResponseHeaders(200, 0); call.responseBody.use { it.write(app) } }
        start()
    }
    private val base = "http://127.0.0.1:${server.address.port}"
    private val updates = Updates(RuntimeEnvironment.getApplication(), CoroutineScope(Dispatchers.Default), "$base/latest")

    @After fun stop() = server.stop(0)

    private fun release(version: String, size: Int = app.size, sha: String = MessageDigest.getInstance("SHA-256").digest(app).joinToString("") { "%02x".format(it) }) =
        """{"tag_name":"v$version","body":"x","assets":[{"name":"rufin-wear-watch.apk","size":1,"browser_download_url":"$base/no"},
            {"name":"rufin-wear-phone.apk","size":$size,"digest":"sha256:$sha","browser_download_url":"$base/app"}]}"""

    private fun settled(): Update = runBlocking { withTimeout(20_000) { updates.progress.first { it !is Update.Checking && it !is Update.Loading && it != Update.Unchecked } } }

    @Test fun `a newer version is found, downloaded and handed to Android`() {
        answer = release("99.0")
        updates.check()
        val found = settled() as Update.Available
        assertEquals("99.0", found.release.version)
        updates.load(found.release)
        val loaded = settled() as Update.Loaded
        assertArrayEquals(app, loaded.file.readBytes())
        val intent = updates.install(loaded)
        assertEquals("application/vnd.android.package-archive", intent.type)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertArrayEquals(app, RuntimeEnvironment.getApplication().contentResolver.openInputStream(intent.data!!)!!.use { it.readBytes() })
        assertTrue((updates.progress.value as Update.Loaded).shown)
    }

    @Test fun `this version is the newest, and isn't looked up again right away`() {
        answer = release(updates.version)
        updates.checkIfDue()
        assertEquals(Update.Current, settled())
        updates.checkIfDue()
        assertEquals(Update.Current, updates.progress.value)
        assertEquals(1, asked)
    }

    @Test fun `no release, or an answer that is none, is no update`() {
        status = 404
        updates.check(); assertEquals(Update.NotChecked, settled())
        status = 200; answer = "<html>"
        updates.check(); assertEquals(Update.NotChecked, settled())
    }

    @Test fun `a damaged download isn't installed`() {
        for (wrong in listOf(release("99.0", sha = "00"), release("99.0", size = app.size + 1))) {
            answer = wrong
            updates.check()
            updates.load((settled() as Update.Available).release)
            assertEquals("The download was damaged. Try again.", (settled() as Update.Available).problem)
        }
    }

    @Test fun `versions compare by number`() {
        assertTrue(Updates.newer("0.10.0", "0.9.3"))
        assertTrue(Updates.newer("1.0", "0.9.9"))
        assertTrue(Updates.newer("0.6.1", "0.6"))
        assertFalse(Updates.newer("0.6.0", "0.6.0"))
        assertFalse(Updates.newer("0.6", "0.6.0"))
        assertFalse(Updates.newer("0.5.9", "0.6.0"))
        assertNull(Updates.read("""{"tag_name":"v1.0"}""").app)
    }
}
