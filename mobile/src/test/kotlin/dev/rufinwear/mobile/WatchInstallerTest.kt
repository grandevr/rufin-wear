package dev.rufinwear.mobile

import com.flyfish233.crypto.spake2.Spake2Context
import com.flyfish233.crypto.spake2.Spake2Role
import java.io.IOException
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
    private open inner class Device(private val kind: String = "nosdcard,watch") : Adb {
        override suspend fun pair(at: Address, code: String) { done += "pair $code" }
        override suspend fun kind(at: Address) = kind
        override suspend fun install(at: Address, app: ByteArray) { done += "install ${app.size} on ${at.host}:${at.port}" }
    }

    private fun run(device: Adb, address: String, code: String = ""): Install = runBlocking {
        val installer = WatchInstaller(RuntimeEnvironment.getApplication(), CoroutineScope(Dispatchers.Default), device) { ByteArray(3) }
        installer.start(code, address)
        withTimeout(30_000) { installer.progress.first { it !is Install.Working } }
    }

    @Test fun `a watch that is paired gets the app`() {
        assertEquals(Install.Done, run(Device(), " 192.168.1.20:37123 "))
        assertEquals(listOf("install 3 on 192.168.1.20:37123"), done)
    }

    @Test fun `a watch that isn't found after pairing is asked for`() {
        assertEquals(Install.Paired, run(Device(), "192.168.1.20:41447", "123456"))
        assertEquals(listOf("pair 123456"), done)
    }

    @Test fun `nothing is installed on what is no watch, or can't be reached`() {
        assertEquals(Install.Failed("192.168.1.9 isn't a watch. Type the address your watch shows."), run(Device("nosdcard"), "192.168.1.9:5555"))
        assertTrue((run(Device(), "192.168.1.9") as Install.Failed).reason.startsWith("Type the address"))
        val away = object : Device() { override suspend fun kind(at: Address): String = throw IOException("refused") }
        assertTrue((run(away, "192.168.1.9:5555") as Install.Failed).reason.startsWith("Couldn't reach your watch"))
        val unknown = object : Device() { override suspend fun kind(at: Address): String = throw NotPaired(IOException("closed")) }
        assertTrue((run(unknown, "192.168.1.9:5555") as Install.Failed).reason.startsWith("Your watch doesn't know this phone"))
        assertTrue(done.isEmpty())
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
        assertEquals(Install.Done, run(stubborn, "192.168.1.20:37123"))
        assertEquals(listOf("install 3 on 192.168.1.20:37123", "prepare"), done)
    }
}
