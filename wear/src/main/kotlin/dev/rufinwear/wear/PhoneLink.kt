package dev.rufinwear.wear

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.wear.remote.interactions.RemoteActivityHelper
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import dev.rufinwear.protocol.Problem
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.Wire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout

/** Why there is nothing to show. */
sealed interface Trouble {
    /** No phone with the phone app is in reach. */
    data object NoPhone : Trouble

    /** The phone is there but its app did not answer in time. */
    data object NoAnswer : Trouble
    data class Rufin(val problem: Problem, val message: String) : Trouble
}

class TroubleException(val trouble: Trouble) : Exception(trouble.toString())

/** The way to the phone. */
interface PhoneLink {
    /** The phone's answer. Fails with [TroubleException]. */
    suspend fun ask(request: Request): Reply
    suspend fun openOnPhone()
}

/** Turns an answer that is a failure into one. */
suspend fun PhoneLink.get(request: Request): Reply = ask(request).also {
    if (it is Reply.Failed) throw TroubleException(Trouble.Rufin(it.problem, it.message))
}

/** Over the Wearable Data Layer, which uses Bluetooth, or Wi-Fi when Bluetooth is out of reach. */
class WearLink(private val context: Context) : PhoneLink {
    private val messages = Wearable.getMessageClient(context)
    private val capabilities = Wearable.getCapabilityClient(context)
    @Volatile private var phone: String? = null

    private suspend fun phone(): String = phone ?: run {
        val nodes = capabilities.getCapability(Wire.PHONE_CAPABILITY, CapabilityClient.FILTER_REACHABLE).await().nodes
        (nodes.firstOrNull { it.isNearby } ?: nodes.firstOrNull())?.id ?: throw TroubleException(Trouble.NoPhone)
    }.also { phone = it }

    /** The phone tells by it when this app is older than the one it carries. */
    private val version by lazy { (context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode % 100_000).toInt() }

    override suspend fun ask(request: Request): Reply = try {
        val told = if (request is Request.Watch) request.copy(version = version) else request
        withTimeout(TIMEOUT) { Wire.reply(messages.sendRequest(phone(), Wire.PATH, Wire.encode(told)).await()) }
    } catch (_: TimeoutCancellationException) {
        phone = null
        throw TroubleException(Trouble.NoAnswer)
    } catch (_: CancellationException) {
        // Either nobody waits any more, or Play services dropped the request, which must not end what waits for it.
        currentCoroutineContext().ensureActive()
        phone = null
        throw TroubleException(Trouble.NoPhone)
    } catch (_: ApiException) {
        phone = null
        throw TroubleException(Trouble.NoPhone)
    } catch (_: IllegalArgumentException) {
        // An answer this version can't read.
        throw TroubleException(Trouble.Rufin(Problem.Failed, "Update Rufin Wear on the phone and on the watch"))
    }

    override suspend fun openOnPhone() {
        RemoteActivityHelper(context).startRemoteActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse("rufinwear://setup")).addCategory(Intent.CATEGORY_BROWSABLE), phone(),
        ).await()
    }

    private companion object { const val TIMEOUT = 20_000L }
}
