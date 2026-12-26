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
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okio.Buffer
import okio.Path.Companion.toOkioPath

/** How putting the app on the watch goes. */
sealed interface Install {
    data object Idle : Install
    data class Working(val step: String) : Install
    /** It can't go on without [need]. [problem] is what went wrong, and [fresh] tells that what was typed is used up. */
    data class Asks(val need: Need, val problem: String? = null, val fresh: Boolean = true) : Install
    data class Failed(val reason: String) : Install
    data object Done : Install
}

/** What the installer can't find out by itself. */
enum class Need {
    /** Nothing to type: the watch doesn't answer, as one that is locked or asleep, and has to be woken. */
    Watch,
    /** Where the watch is. */
    Address,
    /** The code for pairing. */
    Code,
    /** The code, and the address next to it. */
    CodeAndAddress,
    /** Nothing to type: the watch is paired but takes no connection, which turning wireless debugging off and on again helps. */
    Restart,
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
class NotPaired(cause: Throwable) : IOException(cause) {
    companion object {
        private val REFUSALS = listOf("certificate_unknown", "certificate_required", "bad_certificate", "unknown_ca", "access_denied")

        /** Whether [failure] is a watch refusing this phone's key. It often does so only once the connection seems made, and Kadb passes that on as it is. */
        fun told(failure: Throwable) = generateSequence(failure) { it.cause }
            .any { it is SSLException && REFUSALS.any { refusal -> it.message.orEmpty().contains(refusal, ignoreCase = true) } }
    }
}

/** What the installer needs of ADB. */
interface Adb {
    suspend fun pair(at: Address, code: String)

    /** The device's kinds, such as "nosdcard,watch". */
    suspend fun kind(at: Address): String
    suspend fun install(at: Address, app: ByteArray)

    /** Has the watch prepare the app now. By itself it does so only some night on the charger, and starts the app slowly until then. */
    suspend fun prepare(at: Address) = Unit
}

/** Finds devices with wireless debugging on the network. */
interface Nearby : AutoCloseable {
    /** One to connect to, on [host] if given. */
    suspend fun connectable(host: String? = null): Address?

    /** One that shows a pairing code. */
    suspend fun pairing(): Address?

    /** Where [host] takes connections, for one that doesn't announce itself. */
    suspend fun open(host: String): List<Address> = emptyList()
}

/**
 * Installs the watch app this app carries, over the watch's wireless debugging. [known] tells whether a watch ever let
 * this phone in, and [letIn] is told when one does.
 */
class WatchInstaller(private val context: Context, private val scope: CoroutineScope, private val adb: Adb = OverWifi(context, scope),
    private val look: () -> Nearby = { OnNetwork(context) },
    private val installed: () -> Unit = {}, private val known: () -> Boolean = { true }, private val letIn: () -> Unit = {}, private val patience: Long = 40_000,
    private val app: () -> ByteArray = { context.assets.open("watch.apk").use { it.readBytes() } }) {
    private val state = MutableStateFlow<Install>(Install.Idle)
    val progress: StateFlow<Install> = state.asStateFlow()

    /** Where a watch is that turned this phone down, to go on there once it is paired. */
    private var unpaired: Address? = null

    /** The host that was paired last, to look for its port there should it not announce itself. */
    private var pairedHost: String? = null

    /**
     * Starts with nothing, and asks for what turns out to be missing: a pairing [code] if the watch doesn't know this
     * phone, and the [address] the watch shows if it isn't found on the network.
     */
    fun start(code: String, address: String) {
        if (state.value is Install.Working) return
        state.value = Install.Working("Looking for your watch…")
        scope.launch {
            // Errors as well, such as a library missing on this phone: the screen must not wait for ever.
            state.value = try { run(code, address) } catch (failure: Throwable) {
                Log.w("RufinWear", "The watch app was not installed", failure)
                Install.Failed(reason(failure))
            }
        }
    }

    private suspend fun run(code: String, address: String): Install {
        val typed = if (address.isBlank()) null else Address.of(address)
            ?: return Install.Asks(if (code.isEmpty()) Need.Address else Need.CodeAndAddress, "Type the address as the watch shows it, such as 192.168.1.20:37123.", fresh = false)
        if (code.isEmpty()) return reach(typed)
        val paired = look().use { nearby ->
            val pairing = typed ?: nearby.pairing() ?: return Install.Asks(Need.CodeAndAddress, NOT_PAIRING, fresh = false)
            state.value = Install.Working("Pairing…")
            try { adb.pair(pairing, code) } catch (failure: Exception) {
                if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
                Log.w("RufinWear", "Pairing failed", failure)
                return Install.Asks(if (typed == null) Need.Code else Need.CodeAndAddress, "Pairing didn't work. The watch shows a new code each time, so check that you have the latest one.")
            }
            letIn()
            pairedHost = pairing.host
            state.value = Install.Working("Connecting…")
            unpaired?.takeIf { it.host == pairing.host }
                // One whose address had to be typed most likely doesn't announce itself for this either.
                ?: withTimeoutOrNull(if (typed == null) ROUND else GLANCE) { nearby.connectable(pairing.host) }
                ?: nearby.open(pairing.host).firstOrNull { it != pairing && answers(it) }
                ?: return Install.Asks(Need.Restart)
        }
        return reach(paired, Install.Asks(Need.Restart))
    }

    /**
     * Installs on the watch at [at], or on the one the network has. A watch that is locked or asleep may be slow to
     * show up, to let this phone in or to answer at all, so this goes on trying for a while before it asks for anything.
     * [unreached] is what comes of it if nothing answers at a given address.
     */
    private suspend fun reach(at: Address?, unreached: Install = Install.Asks(Need.Address, NOT_REACHED, fresh = false)): Install {
        unpaired = null
        var refused = 0
        // A watch that never met this phone needs pairing whether it is found or not, so there is less to wait for.
        val met = known()
        val end = System.nanoTime() + (if (met) patience else minOf(patience, FIRST)) * 1_000_000
        while (true) {
            val watch = at ?: look().use { nearby ->
                withTimeoutOrNull(ROUND) { nearby.connectable() } ?: pairedHost?.let { host -> nearby.open(host).firstOrNull { answers(it) } }
            }
            if (watch != null) try {
                val kind = ask(watch)
                letIn()
                if ("watch" !in kind) return Install.Asks(Need.Address, "${watch.host} isn't a watch. Type the address your watch shows.")
                return install(watch)
            } catch (failure: NotPaired) {
                Log.w("RufinWear", "The watch turned this phone down", failure)
                // Once may be a watch that was only just woken.
                if (++refused > 1) {
                    unpaired = watch
                    return Install.Asks(Need.Code)
                }
            } catch (failure: Unanswered) { Log.w("RufinWear", "The watch can't be reached", failure) }
            if (System.nanoTime() >= end) return when {
                at != null -> unreached
                met -> Install.Asks(Need.Watch)
                else -> Install.Asks(Need.CodeAndAddress, NOT_FOUND)
            }
            state.value = Install.Working(WAKE)
            delay(PAUSE)
        }
    }

    /** The kind of device at [watch]. */
    private suspend fun ask(watch: Address): String = try { adb.kind(watch) }
        catch (failure: NotPaired) { throw failure }
        catch (failure: IOException) { throw Unanswered(failure) }
        catch (failure: TimeoutCancellationException) { throw Unanswered(failure) }

    /** Whether wireless debugging is what answers at [place]. A watch that was only just paired may still turn this phone down. */
    private suspend fun answers(place: Address): Boolean = try { ask(place); true } catch (_: NotPaired) { true } catch (_: Unanswered) { false }

    private class Unanswered(cause: Throwable) : Exception(cause)

    private suspend fun install(watch: Address): Install {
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

    private fun reason(failure: Throwable): String = when {
        failure is TimeoutCancellationException -> "Your watch didn't answer. Unlock it, keep its Wireless debugging screen open and try again."
        "UPDATE_INCOMPATIBLE" in failure.message.orEmpty() -> "Your watch has a Rufin Wear from another source. Uninstall it there first."
        "INSUFFICIENT_STORAGE" in failure.message.orEmpty() -> "Your watch is out of storage."
        failure.message.orEmpty().startsWith("Install failed") -> failure.message!!
        failure is IOException -> "Lost the connection to your watch. Keep it unlocked with its Wireless debugging screen open, and try again."
        else -> failure.message ?: "It didn't work. Try again."
    }

    private companion object {
        const val NOT_REACHED = "Your watch doesn't answer there. Unlock it, and check the address: the port changes each time Wireless debugging is turned on."
        const val NOT_FOUND = "Couldn't find your watch by itself, but you can still pair it."
        const val PAUSE = 2_000L
        const val FIRST = 15_000L
        const val GLANCE = 4_000L
        const val WAKE = "Looking for your watch… Unlock it and keep its screen on."
        const val NOT_PAIRING = "Couldn't find your watch. Keep the code open on the watch and try again."
    }
}

/** How long one look on the network takes at most. */
private const val ROUND = 12_000L

/** Wireless debugging takes a new port each time, one that Linux hands out by itself: 32768 and up, unless a watch sets it a little lower. */
private val HANDED_OUT = 30_000..60_999

/** The [ports] of [host] that take a connection, as far as it answers within [ms]. */
internal suspend fun openPorts(host: String, ports: IntRange = HANDED_OUT, ms: Long = 25_000): List<Address> = withContext(Dispatchers.IO.limitedParallelism(LOOKERS)) {
    val open = ConcurrentLinkedQueue<Address>()
    val next = AtomicInteger(ports.first)
    val end = System.nanoTime() + ms * 1_000_000
    coroutineScope {
        repeat(LOOKERS) {
            launch {
                while (isActive && System.nanoTime() < end) {
                    val port = next.getAndIncrement()
                    if (port > ports.last) break
                    try { Socket().use { it.connect(InetSocketAddress(host, port), 1_000) }; open += Address(host, port) } catch (_: IOException) { }
                }
            }
        }
    }
    open.toList()
}

/** How many ports are tried at once, each on a thread that waits for the answer. */
private const val LOOKERS = 128

private class OnNetwork(context: Context) : Nearby {
    private val search = KadbMdnsAndroid(context, MdnsConfig(setOf(MdnsServiceType.TLS_CONNECT, MdnsServiceType.TLS_PAIRING)))
    private val started by lazy { search.start() }

    override suspend fun connectable(host: String?) = find { connectDevices.map { Address(it.host, it.port) }.filter { host == null || it.host == host } }
    override suspend fun pairing() = find { pairDevices.map { Address(it.host, it.port) } }
    override suspend fun open(host: String) = openPorts(host)
    override fun close() = search.close()

    /** The first device found that isn't this phone, whose own wireless debugging may be on as well. */
    private suspend fun find(pick: MdnsDiscoveryState.() -> List<Address>): Address? {
        started
        val own = runCatching { NetworkInterface.getNetworkInterfaces().asSequence().flatMap { it.inetAddresses.asSequence() }.map { it.hostAddress?.substringBefore('%') }.toSet() }.getOrDefault(emptySet())
        return withTimeoutOrNull(ROUND) { search.state.mapNotNull { it.pick().firstOrNull { a -> a.host !in own } }.first() }
    }
}

private class OverWifi(private val context: Context, private val scope: CoroutineScope) : Adb {
    private val key = File(context.filesDir, "adb.pem")
    private val ready by lazy { KadbCert.configure(OkioFilePrivateKeyStore(key.toOkioPath())); KadbCert.ensureReady() }

    /** Its sockets don't notice a cancellation, so a wait for them ends without them. */
    private suspend fun <T> within(ms: Long, work: suspend () -> T): T {
        val job = scope.async(Dispatchers.IO) { runCatching { ready; work() } }
        return withTimeout(ms) { job.await() }.getOrElse {
            throw if (it is AdbPairAuthException || NotPaired.told(it)) NotPaired(it) else if (it is Exception && it !is CancellationException) it else IOException(it)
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
