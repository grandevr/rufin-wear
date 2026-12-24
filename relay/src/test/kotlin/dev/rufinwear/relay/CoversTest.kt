package dev.rufinwear.relay

import com.sun.net.httpserver.HttpServer
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Several covers in one message, from a Rufin that has some, lacks some and is slow with others. */
class CoversTest {
    private val slow = CountDownLatch(1)
    private val asked = CopyOnWriteArrayList<String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        createContext("/") { it.sendResponseHeaders(404, -1); it.close() }
        createContext("/api/artwork") { call ->
            val uri = URLDecoder.decode(call.requestURI.rawQuery, "UTF-8").substringAfter("uri=").substringBefore("&")
            asked += uri
            if (uri == "slow") slow.await()
            val image = when (uri) { "a1", "a2" -> ByteArray(500) { 1 }; "b", "slow" -> ByteArray(700) { 2 }; "big1" -> ByteArray(30_000) { 3 }; "big2" -> ByteArray(30_000) { 4 }; else -> null }
            if (image == null) call.sendResponseHeaders(404, -1) else { call.sendResponseHeaders(200, image.size.toLong()); call.responseBody.write(image) }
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
    @After fun close() { slow.countDown(); relay.close(); scope.cancel(); server.stop(0) }

    private fun covers(vararg keys: String) = runBlocking { relay.handle(Request.Arts(keys.map { "u:$it" }, 96)) } as Reply.Images

    @Test fun `songs of one album share their cover, and a missing one is told`() {
        val reply = covers("a1", "b", "none", "a2")
        assertEquals(2, reply.sizes.size)
        assertEquals(reply.of[0], reply.of[3])
        assertEquals(Reply.Images.NONE, reply.of[2])
        assertArrayEquals(ByteArray(500) { 1 }, reply.image(reply.of[0]))
        assertArrayEquals(ByteArray(700) { 2 }, reply.image(reply.of[1]))
    }

    @Test fun `a slow one holds up no other, and is not asked of Rufin twice`() {
        val first = covers("a1", "slow")
        assertTrue(first.of[0] >= 0)
        assertEquals(Reply.Images.LATER, first.of[1])
        slow.countDown()
        assertArrayEquals(ByteArray(700) { 2 }, (runBlocking { relay.handle(Request.Art("u:slow", 96)) } as Reply.Image).bytes)
        assertEquals(1, asked.count { it == "slow" })
    }

    @Test fun `what has no room in the message comes with the next`() {
        val first = covers("big1", "big2")
        assertEquals(listOf(0, Reply.Images.LATER), first.of)
        assertArrayEquals(ByteArray(30_000) { 4 }, covers("big2").image(0))
    }
}
