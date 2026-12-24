package dev.rufinwear.relay

import com.sun.net.httpserver.HttpServer
import dev.rufinwear.protocol.Command
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** Skipping on another device, with a Rufin that offers to continue there only what stopped after the phone itself did. */
class PeerSeekTest {
    private val commands = CopyOnWriteArrayList<String>()
    @Volatile private var plays = true
    /** When the device and the phone stopped last, on Rufin's clock. The phone's own pause is noted [late]. */
    @Volatile private var stopped = 1
    @Volatile private var own = 0
    @Volatile private var late = 0

    private fun connect(): String {
        val offer = if (!plays && stopped > own) """{"key":"desk@$stopped","device":"desk","subtitle":"Song · Artist · at 1:40"}""" else "null"
        return """{"settings":{"name":"Phone","enabled":true},"devices":[{"id":"desk","name":"Desktop","enrolled":true,"reachable":true}],
            "sessions":[{"device":"desk","title":"Song","playing":$plays,"track":{"media_uri":"u","metadata":{"title":"Song","artist":"Artist","duration_millis":180000}}}],"continuation":$offer}"""
    }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        createContext("/") { call ->
            val body = when (call.requestURI.path) {
                "/api/connect" -> {
                    if (call.requestMethod == "POST") {
                        val command = Json.parseToJsonElement(call.requestBody.readBytes().decodeToString()).jsonObject.obj("command")!!
                        commands += command.text("command")!! + (command.long("millis")?.let { " $it" } ?: "")
                        when (command.text("command")) { "play" -> plays = true; "pause" -> { plays = false; stopped = maxOf(stopped, own) + 1; if (late > 0) { late--; own = stopped + 1 } } }
                    }
                    connect()
                }
                "/api/playback" -> """{"state":"paused"}"""
                else -> null
            }?.toByteArray()
            if (body == null) call.sendResponseHeaders(404, -1) else { call.sendResponseHeaders(200, body.size.toLong()); call.responseBody.write(body) }
            call.close()
        }
        start()
    }
    private val scope = CoroutineScope(Dispatchers.Default)
    private val relay = Relay(RufinClient(object : SignInStore {
        override var signIn: SignIn? = SignIn.Token("t")
        override val address = "http://127.0.0.1:${server.address.port}"
    }), object : Host {
        override val volume = null
        override val rufinInstalled = true
        override fun wake() = Unit
        override fun release() = Unit
        override fun shrink(image: ByteArray, size: Int) = null
    }, scope)
    @After fun close() { relay.close(); scope.cancel(); server.stop(0) }

    private fun skip() = runBlocking { relay.handle(Request.Do(Command.SeekBy(20_000), "desk")) }

    @Test fun `it pauses, reads the place, and plays on from the new one`() {
        assertEquals(Reply.Done, skip())
        assertEquals(listOf("pause", "seek 120000", "play"), commands)
    }

    @Test fun `it stops the device once more when the phone's own pause came in between`() {
        late = 1
        assertEquals(Reply.Done, skip())
        assertEquals(listOf("pause", "play", "pause", "seek 120000", "play"), commands)
    }

    @Test fun `it leaves the device playing when there is no place to be had`() {
        late = 99
        assertEquals("Rufin didn't tell its position", (skip() as Reply.Failed).message)
        assertEquals("play", commands.last())
    }
}
