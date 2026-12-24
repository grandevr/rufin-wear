package dev.rufinwear.relay

import com.sun.net.httpserver.HttpServer
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Test

/** What a real Rufin can't be made to do on demand. */
class PositionTest {
    private val next = CountDownLatch(1)
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        fun song(title: String) = """{"state":"playing","position_ms":0,"duration_ms":180000,"current":{"track":{"uri":"$title","title":"$title"}}}"""
        createContext("/") { it.sendResponseHeaders(404, -1); it.close() }
        for ((path, body) in listOf("/api/playback" to song("One"), "/api/connect" to "{}", "/api/playback/outputs" to "{}")) createContext(path) { call ->
            when (call.requestURI.path) {
                path -> { call.sendResponseHeaders(200, body.length.toLong()); call.responseBody.use { it.write(body.toByteArray()) } }
                "/api/playback/events", "/api/connect/events" -> {
                    call.sendResponseHeaders(200, 0)
                    next.await()
                    if (path == "/api/playback") call.responseBody.write("event: playback\ndata: ${song("Two")}\n\n".toByteArray())
                    call.responseBody.flush()
                }
                else -> { call.sendResponseHeaders(404, -1); call.close() }
            }
        }
        start()
    }

    @Test fun `closing the setup screen does not take Rufin away from a watch`() {
        val scope = CoroutineScope(Dispatchers.Default)
        var releases = 0
        val relay = Relay(RufinClient(object : SignInStore {
            override var signIn: SignIn? = SignIn.Token("t")
            override val address = "http://127.0.0.1:${server.address.port}"
        }), object : Host {
            override val volume = null
            override val rufinInstalled = true
            override fun wake() = Unit
            override fun release() { releases++ }
            override fun shrink(image: ByteArray, size: Int) = null
        }, scope)
        relay.releaseIfIdle()
        assertEquals("nobody watches", 1, releases)
        runBlocking { relay.handle(Request.Watch(0, 5_000)) }
        relay.releaseIfIdle()
        assertEquals("a watch does", 1, releases)
        relay.close(); scope.cancel(); next.countDown(); server.stop(0)
    }

    @Test fun `a song on its way says so`() {
        fun read(state: String) = playback(Json.parseToJsonElement("""{"state":"$state"}""").jsonObject)
        for (state in listOf("resolving", "buffering", "loading")) assertTrue(state, read(state).loading)
        for (state in listOf("playing", "paused", "stopped")) assertTrue(state, !read(state).loading)
    }

    @Test fun `a song that starts at zero, as the one before did, is at zero`() {
        val scope = CoroutineScope(Dispatchers.Default)
        val relay = Relay(RufinClient(object : SignInStore {
            override var signIn: SignIn? = SignIn.Token("t")
            override val address = "http://127.0.0.1:${server.address.port}"
        }), object : Host {
            override val volume = null
            override val rufinInstalled = true
            override fun wake() = Unit
            override fun release() = Unit
            override fun shrink(image: ByteArray, size: Int) = null
        }, scope)
        fun state(since: Long = 0) = (runBlocking { relay.handle(Request.Watch(since, 5_000)) } as Reply.Current).state
        val first = state()
        assertEquals("One", first.playback.title)
        Thread.sleep(1_500)
        next.countDown()
        val second = state(first.revision)
        assertEquals("Two", second.playback.title)
        assertTrue("${second.playback.positionMs}", second.playback.positionMs < 700)
        relay.close(); scope.cancel(); server.stop(0)
    }
}
