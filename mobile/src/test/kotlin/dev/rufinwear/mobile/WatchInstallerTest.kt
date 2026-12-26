package dev.rufinwear.mobile

import com.flyfish233.crypto.spake2.Spake2Context
import com.flyfish233.crypto.spake2.Spake2Role
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import javax.net.ssl.SSLProtocolException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class WatchInstallerTest {
    private val done = mutableListOf<String>()
    private var met = false
    private open inner class Device(private val kind: String = "nosdcard,watch") : Adb {
        override suspend fun pair(at: Address, code: String) { done += "pair $code" }
        override suspend fun kind(at: Address) = kind
        override suspend fun install(at: Address, app: ByteArray) { done += "install ${app.size} on ${at.host}:${at.port}" }
    }

    /** The network: what a search for a watch, or for one that shows a code, finds. */
    private inner class Network(var watch: Address? = null, var pairing: Address? = null, var open: List<Address> = emptyList()) : Nearby {
        override suspend fun connectable(host: String?) = watch?.takeIf { host == null || it.host == host }
        override suspend fun pairing() = pairing
        override suspend fun open(host: String) = open.filter { it.host == host }
        override fun close() = Unit
    }

    /** A watch that knows this phone only once it is paired. */
    private inner class Stranger : Device() {
        var paired = false
        override suspend fun pair(at: Address, code: String) { if (code != "123456") throw IOException("wrong"); super.pair(at, code); paired = true }
        override suspend fun kind(at: Address): String = if (paired) super.kind(at) else throw NotPaired(IOException("closed"))
    }

    private fun installer(device: Adb, network: Nearby = Network(), patience: Long = if (device is Stranger) 20_000 else 0, known: Boolean = true) =
        WatchInstaller(RuntimeEnvironment.getApplication(), CoroutineScope(Dispatchers.Default), device, { network }, known = { known || met }, letIn = { met = true }, patience = patience) { ByteArray(3) }

    private fun WatchInstaller.run(code: String = "", address: String = ""): Install = runBlocking {
        start(code, address)
        withTimeout(30_000) { progress.first { it !is Install.Working } }
    }

    @Test fun `a watch that is paired gets the app without being asked for anything`() {
        assertEquals(Install.Done, installer(Device(), Network(watch = Address("192.168.1.20", 37123))).run())
        assertEquals(Install.Done, installer(Device()).run(address = " 192.168.1.21:37123 "))
        assertEquals(listOf("install 3 on 192.168.1.20:37123", "install 3 on 192.168.1.21:37123"), done)
    }

    @Test fun `a watch that doesn't know this phone needs only a code`() {
        val installer = installer(Stranger(), Network(Address("192.168.1.20", 37123), Address("192.168.1.20", 41447)))
        assertEquals(Install.Asks(Need.Code), installer.run())
        val wrong = installer.run("654321") as Install.Asks
        assertEquals(Need.Code, wrong.need)
        assertTrue(wrong.fresh && wrong.problem!!.startsWith("Pairing didn't work"))
        assertEquals(Install.Done, installer.run("123456"))
        assertEquals(listOf("pair 123456", "install 3 on 192.168.1.20:37123"), done)
    }

    @Test fun `on a network that finds nothing, each address is asked for once`() {
        val installer = installer(Stranger(), patience = 3_000)
        assertEquals(Install.Asks(Need.Watch), installer.run())
        assertEquals(Install.Asks(Need.Code), installer.run(address = "192.168.1.20:37123"))
        // The code may still be good, so what was typed stays.
        assertEquals(Need.CodeAndAddress to false, (installer.run("123456") as Install.Asks).let { it.need to it.fresh })
        assertEquals(Install.Done, installer.run("123456", "192.168.1.20:41447"))
        assertEquals(listOf("pair 123456", "install 3 on 192.168.1.20:37123"), done)
    }

    @Test fun `a paired watch that takes no connection has to be restarted, and is then found by itself`() {
        val network = Network(open = listOf(Address("192.168.1.20", 41447)))
        val installer = installer(Stranger(), network)
        assertEquals(Install.Asks(Need.Restart), installer.run("123456", "192.168.1.20:41447"))
        network.open = listOf(Address("192.168.1.20", 37123))
        assertEquals(Install.Done, installer.run())
        assertEquals(listOf("pair 123456", "install 3 on 192.168.1.20:37123"), done)
    }

    @Test fun `a watch that is found after pairing but doesn't answer has to be restarted too`() {
        val stuck = object : Device() { override suspend fun kind(at: Address): String = throw IOException("refused") }
        val installer = installer(stuck, Network(Address("192.168.1.20", 37123), Address("192.168.1.20", 41447)))
        assertEquals(Install.Asks(Need.Restart), installer.run("123456"))
    }

    @Test fun `a watch that never met this phone and isn't found can be paired right away`() {
        val watch = Stranger()
        val network = Network(open = listOf(Address("192.168.1.20", 41447), Address("192.168.1.20", 40000), Address("192.168.1.20", 37123)))
        val installer = installer(watch, network, patience = 0, known = false)
        val asks = installer.run() as Install.Asks
        assertEquals(Need.CodeAndAddress, asks.need)
        assertTrue(asks.problem!!.startsWith("Couldn't find your watch by itself"))
        // Its other port is found without its announcement.
        assertEquals(Install.Done, installer.run("123456", "192.168.1.20:41447"))
        assertEquals(listOf("pair 123456", "install 3 on 192.168.1.20:40000"), done)
        // From then on it is only slow to answer.
        network.open = emptyList()
        assertEquals(Install.Asks(Need.Watch), installer.run())
    }

    @Test fun `what else is open on the watch is passed over`() {
        val watch = object : Device() {
            override suspend fun kind(at: Address): String = if (at.port == 37123) super.kind(at) else throw IOException("no ADB")
        }
        val installer = installer(watch, Network(open = listOf(Address("192.168.1.20", 40000), Address("192.168.1.20", 37123))))
        assertEquals(Install.Done, installer.run("123456", "192.168.1.20:41447"))
        assertEquals("install 3 on 192.168.1.20:37123", done.last())
    }

    @Test fun `open ports are found among all that could be`() {
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            val port = server.localPort
            val started = System.nanoTime()
            val found = runBlocking { openPorts("127.0.0.1") }
            println("searched all ports in ${(System.nanoTime() - started) / 1_000_000} ms")
            assertTrue("$port in $found", Address("127.0.0.1", port) in found)
        }
        runBlocking { assertEquals(emptyList<Address>(), openPorts("127.0.0.1", 1..3)) }
    }

    @Test fun `nothing is installed on what is no watch, or can't be reached`() {
        assertEquals(Install.Asks(Need.Address, "192.168.1.9 isn't a watch. Type the address your watch shows."), installer(Device("nosdcard")).run(address = "192.168.1.9:5555"))
        assertTrue((installer(Device()).run(address = "192.168.1.9") as Install.Asks).problem!!.startsWith("Type the address"))
        val away = object : Device() { override suspend fun kind(at: Address): String = throw IOException("refused") }
        assertTrue((installer(away).run(address = "192.168.1.9:5555") as Install.Asks).problem!!.startsWith("Your watch doesn't answer there"))
        assertEquals(Install.Asks(Need.Watch), installer(away, Network(Address("192.168.1.9", 5555))).run())
        assertTrue(done.isEmpty())
        val full = object : Device() { override suspend fun install(at: Address, app: ByteArray) = throw IOException("Install failed: INSUFFICIENT_STORAGE") }
        assertEquals(Install.Failed("Your watch is out of storage."), installer(full).run(address = "192.168.1.9:5555"))
    }

    @Test fun `a watch that wakes up late is waited for`() {
        val network = Network()
        var asked = 0
        val sleepy = object : Device() {
            override suspend fun kind(at: Address): String = if (++asked == 1) throw IOException("asleep") else super.kind(at)
        }
        val installer = installer(sleepy, network, patience = 20_000)
        installer.start("", "")
        runBlocking {
            withTimeout(10_000) { installer.progress.first { it is Install.Working && "Unlock" in it.step } }
            network.watch = Address("192.168.1.20", 37123)
            assertEquals(Install.Done, withTimeout(20_000) { installer.progress.first { it !is Install.Working } })
        }
        assertEquals(2, asked)
    }

    @Test fun `a watch has to turn this phone down twice before a code is asked for`() {
        val network = Network(Address("192.168.1.20", 37123))
        var refusals = 1
        val locked = object : Device() {
            override suspend fun kind(at: Address): String = if (refusals-- > 0) throw NotPaired(IOException("locked")) else super.kind(at)
        }
        val installer = installer(locked, network, patience = 20_000)
        assertEquals(Install.Done, installer.run())
        refusals = 2
        assertEquals(Install.Asks(Need.Code), installer.run())
    }

    @Test fun `a refused key is told from a broken connection`() {
        val refusal = SSLProtocolException("Read error: ssl=0x715b: Failure in SSL library, usually a protocol error\nerror:10000416:SSL routines:OPENSSL_internal:SSLV3_ALERT_CERTIFICATE_UNKNOWN")
        assertTrue(NotPaired.told(refusal))
        assertTrue(NotPaired.told(IOException(refusal)))
        assertFalse(NotPaired.told(SSLProtocolException("Connection reset by peer")))
        assertFalse(NotPaired.told(IOException("refused")))
    }

    @Test fun `addresses read as the watch shows them`() {
        assertEquals(Address("192.168.1.20", 37123), Address.of("192.168.1.20:37123"))
        assertEquals(Address("fe80::1", 5555), Address.of("[fe80::1]:5555"))
        for (wrong in listOf("", "192.168.1.20", "192.168.1.20:", ":5555", "192.168.1.20:99999", "a b:1")) assertNull(wrong, Address.of(wrong))
    }

    @Test fun `both sides of a pairing agree only on the same code`() {
        fun keys(one: String, other: String): Pair<ByteArray, ByteArray> {
            val alice = Spake2Context(Spake2Role.Alice, "a".toByteArray(), "b".toByteArray())
            val bob = Spake2Context(Spake2Role.Bob, "b".toByteArray(), "a".toByteArray())
            val (hers, his) = alice.generateMessage(one.toByteArray()) to bob.generateMessage(other.toByteArray())
            return alice.processMessage(his)!! to bob.processMessage(hers)!!
        }
        keys("123456", "123456").let { (one, other) -> assertArrayEquals(one, other) }
        keys("123456", "123457").let { (one, other) -> assertFalse(one.contentEquals(other)) }
        val alone = Spake2Context(Spake2Role.Alice, ByteArray(1), ByteArray(1)).apply { generateMessage(ByteArray(6)) }
        assertNull(alone.processMessage(ByteArray(31)))
        assertNull(alone.processMessage(null))
    }

    @Test fun `an app the watch won't prepare is installed all the same`() {
        val stubborn = object : Device() { override suspend fun prepare(at: Address) { done += "prepare"; throw IOException("not allowed") } }
        assertEquals(Install.Done, installer(stubborn).run(address = "192.168.1.20:37123"))
        assertEquals(listOf("install 3 on 192.168.1.20:37123", "prepare"), done)
    }
}
