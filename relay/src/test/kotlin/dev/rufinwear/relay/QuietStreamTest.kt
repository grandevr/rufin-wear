package dev.rufinwear.relay

import com.sun.net.httpserver.HttpServer
import dev.rufinwear.protocol.Command
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.Status
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A Rufin that is paused tells nothing on its event streams, for as long as it is. */
class QuietStreamTest {
    @Volatile private var song = "One"
    @Volatile private var state = "paused"
    private val streams = CopyOnWriteArrayList<String>()
    private val rufin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        createContext("/") { call ->
            val path = call.requestURI.path
            if (path.endsWith("/events")) { streams += path; call.sendResponseHeaders(200, 0); call.responseBody.flush(); return@createContext }
            if (path == "/api/playback/next") { song = "Two"; state = "playing" }
            val body = when (path) {
                "/api/playback" -> """{"state":"$state","position_ms":1000,"duration_ms":180000,"current":{"track":{"uri":"$song","title":"$song"}}}"""
                "/api/connect", "/api/playback/outputs", "/api/playback/next" -> "{}"
                else -> { call.sendResponseHeaders(404, -1); call.close(); return@createContext }
            }
            call.sendResponseHeaders(200, body.length.toLong()); call.responseBody.use { it.write(body.toByteArray()) }
        }
        start()
    }
    private val scope = CoroutineScope(Dispatchers.Default)
    private var released = 0
    private val relay = Relay(RufinClient(object : SignInStore {
        override var signIn: SignIn? = SignIn.Token("t")
        override val address = "http://127.0.0.1:${rufin.address.port}"
    }), object : Host {
        override val volume = null
        override val rufinInstalled = true
        override fun wake() = Unit
        override fun release() { released++ }
        override fun shrink(image: ByteArray, size: Int) = null
    }, scope)

    @After fun close() { relay.close(); scope.cancel(); rufin.stop(0) }

    private fun ask(since: Long = 0, wait: Long = 0) = (runBlocking { relay.handle(Request.Watch(since, wait)) } as Reply.Current).state

    @Test fun `a watch that comes back after a while sees what plays now`() {
        assertEquals("One", ask().playback.title)
        // One question alone, as from the tile, has Rufin followed for ten seconds.
        Thread.sleep(11_000)
        assertEquals("it stopped following", 1, released)
        song = "Two"; state = "playing"
        val now = ask().playback
        assertEquals("Two", now.title); assertEquals(Status.Playing, now.status)
    }

    @Test fun `what a button did shows, even when the stream doesn't tell`() {
        val before = ask()
        runBlocking { relay.handle(Request.Do(Command.Next)) }
        val after = ask(before.revision, 3_000)
        assertEquals("Two", after.playback.title); assertEquals(Status.Playing, after.playback.status)
    }

    @Test fun `a stream that went silent in the middle of a song is not believed for long`() {
        state = "playing"
        val before = ask()
        song = "Three"
        assertEquals("Three", ask(before.revision, 8_000).playback.title)
        assertTrue(streams.isNotEmpty())
    }
}
