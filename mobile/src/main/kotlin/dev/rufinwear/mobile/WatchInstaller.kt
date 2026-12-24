package dev.rufinwear.mobile

import android.content.Context
import android.util.Log
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.cert.KadbCert
import com.flyfishxu.kadb.cert.OkioFilePrivateKeyStore
import com.flyfishxu.kadb.exception.AdbPairAuthException
import com.flyfishxu.kadb.mdns.KadbMdnsAndroid
import com.flyfishxu.kadb.mdns.MdnsConfig
import com.flyfishxu.kadb.mdns.MdnsDiscoveryState
import com.flyfishxu.kadb.mdns.MdnsServiceType
import java.io.File
import java.io.IOException
import java.net.NetworkInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okio.Buffer
import okio.Path.Companion.toOkioPath

/** How putting the app on the watch goes. */
sealed interface Install {
    data object Idle : Install
    data class Working(val step: String) : Install
    /** Paired, but the watch has to be typed in once more to go on. */
    data object Paired : Install
    data class Failed(val reason: String) : Install
    data object Done : Install
}

/** An address and port, as the watch shows them. */
data class Address(val host: String, val port: Int) {
    companion object {
        fun of(text: String): Address? = text.trim().let { typed ->
            val port = typed.substringAfterLast(':', "").toIntOrNull()?.takeIf { it in 1..65535 }
            val host = typed.substringBeforeLast(':').trim('[', ']')
            if (port == null || host.isBlank() || host.any(Char::isWhitespace)) null else Address(host, port)
        }
    }
}

/** The watch turned this phone down, as one it isn't paired with. */
class NotPaired(cause: Throwable) : IOException(cause)

/** What the installer needs of ADB. */
interface Adb {
    suspend fun pair(at: Address, code: String)

    /** The device's kinds, such as "nosdcard,watch". */
    suspend fun kind(at: Address): String
    suspend fun install(at: Address, app: ByteArray)

    /** Has the watch prepare the app now. By itself it does so only some night on the charger, and starts the app slowly until then. */
    suspend fun prepare(at: Address) = Unit
}

/** Installs the watch app this app carries, over the watch's wireless debugging. */
class WatchInstaller(private val context: Context, private val scope: CoroutineScope, private val adb: Adb = OverWifi(context, scope),
    private val installed: () -> Unit = {}, private val app: () -> ByteArray = { context.assets.open("watch.apk").use { it.readBytes() } }) {
    private val state = MutableStateFlow<Install>(Install.Idle)
    val progress: StateFlow<Install> = state.asStateFlow()

    /**
     * Starts with the pairing [code] and the [address] the watch shows. Without an address the watch is looked for on
     * the network, and without a code it has to be paired from before.
     */
    fun start(code: String, address: String) {
        if (state.value is Install.Working) return
        state.value = Install.Working("Looking for your watch…")
        scope.launch {
            // Errors as well, such as a library missing on this phone: the screen must not wait for ever.
            state.value = try { run(code, address) } catch (failure: Throwable) {
                if (failure !is Told) Log.w("RufinWear", "The watch app was not installed", failure)
                Install.Failed(reason(failure))
            }
        }
    }

    private suspend fun run(code: String, address: String): Install {
        val typed = if (address.isBlank()) null else Address.of(address) ?: fail("Type the address as the watch shows it, such as 192.168.1.20:37123.")
        val nearby = KadbMdnsAndroid(context, MdnsConfig(setOf(MdnsServiceType.TLS_CONNECT, MdnsServiceType.TLS_PAIRING)))
        nearby.use {
            if (code.isNotEmpty() || typed == null) it.start()
            val watch = if (code.isEmpty()) typed ?: it.state.find { connectDevices.map { d -> Address(d.host, d.port) } } ?: fail(NOT_FOUND) else {
                val pairing = typed ?: it.state.find { pairDevices.map { d -> Address(d.host, d.port) } } ?: fail(NOT_FOUND)
                state.value = Install.Working("Pairing…")
                adb.pair(pairing, code)
                state.value = Install.Working("Connecting…")
                it.state.find { connectDevices.map { d -> Address(d.host, d.port) }.filter { a -> a.host == pairing.host } } ?: return Install.Paired
            }
            state.value = Install.Working("Connecting…")
            if ("watch" !in adb.kind(watch)) fail("${watch.host} isn't a watch. Type the address your watch shows.")
            state.value = Install.Working("Installing…")
            adb.install(watch, app())
            // The app works without it.
            try { adb.prepare(watch) } catch (failure: Exception) {
                if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
                Log.w("RufinWear", "The watch app was not prepared", failure)
            }
            installed()
            return Install.Done
        }
    }

    /** The first device found that isn't this phone, whose own wireless debugging may be on as well. */
    private suspend fun StateFlow<MdnsDiscoveryState>.find(pick: MdnsDiscoveryState.() -> List<Address>): Address? {
        val own = runCatching { NetworkInterface.getNetworkInterfaces().asSequence().flatMap { it.inetAddresses.asSequence() }.map { it.hostAddress?.substringBefore('%') }.toSet() }.getOrDefault(emptySet())
        return withTimeoutOrNull(SEARCH) { mapNotNull { it.pick().firstOrNull { a -> a.host !in own } }.first() }
    }

    private class Told(message: String) : Exception(message)
    private fun fail(reason: String): Nothing = throw Told(reason)

    private fun reason(failure: Throwable): String = when {
        failure is Told -> failure.message!!
        failure is NotPaired -> "Your watch doesn't know this phone yet. Tap Pair new device on the watch and enter the code."
        failure is TimeoutCancellationException -> "Your watch didn't answer. Keep its Wireless debugging screen open and try again."
        "UPDATE_INCOMPATIBLE" in failure.message.orEmpty() -> "Your watch has a Rufin Wear from another source. Uninstall it there first."
        "INSUFFICIENT_STORAGE" in failure.message.orEmpty() -> "Your watch is out of storage."
        failure.message.orEmpty().startsWith("Install failed") -> failure.message!!
        (state.value as? Install.Working)?.step == "Pairing…" -> "Pairing didn't work. Check the code; the watch shows a new one each time."
        failure is IOException -> "Couldn't reach your watch. Both need the same Wi-Fi, and the watch's Wireless debugging screen open."
        else -> failure.message ?: "It didn't work. Try again."
    }

    private companion object {
        const val SEARCH = 12_000L
        const val NOT_FOUND = "Couldn't find your watch. Check that both are on the same Wi-Fi, or type the IP address and port the watch shows."
    }
}

private class OverWifi(private val context: Context, private val scope: CoroutineScope) : Adb {
    private val key = File(context.filesDir, "adb.pem")
    private val ready by lazy { KadbCert.configure(OkioFilePrivateKeyStore(key.toOkioPath())); KadbCert.ensureReady() }

    /** Its sockets don't notice a cancellation, so a wait for them ends without them. */
    private suspend fun <T> within(ms: Long, work: suspend () -> T): T {
        val job = scope.async(Dispatchers.IO) { runCatching { ready; work() } }
        return withTimeout(ms) { job.await() }.getOrElse {
            throw if (it is AdbPairAuthException) NotPaired(it) else if (it is Exception && it !is CancellationException) it else IOException(it)
        }
    }

    override suspend fun pair(at: Address, code: String) = within(20_000) { Kadb.pair(at.host, at.port, code, "Rufin Wear") }

    override suspend fun kind(at: Address): String = within(15_000) {
        Kadb.create(at.host, at.port, 8_000, 8_000).use { it.shell("getprop ro.build.characteristics").output }
    }

    override suspend fun install(at: Address, app: ByteArray) = within(180_000) {
        Kadb.create(at.host, at.port, 8_000, 120_000).use { it.install(Buffer().write(app), app.size.toLong(), "-r") }
    }

    override suspend fun prepare(at: Address) = within(60_000) {
        val name = context.packageName
        Kadb.create(at.host, at.port, 8_000, 55_000).use {
            // The app carries a list of what it needs to start, which goes to the system first.
            it.shell("am broadcast --include-stopped-packages -a androidx.profileinstaller.action.INSTALL_PROFILE $name/androidx.profileinstaller.ProfileInstallReceiver")
            it.shell("cmd package compile -f -m speed-profile $name")
        }
        Unit
    }
}
