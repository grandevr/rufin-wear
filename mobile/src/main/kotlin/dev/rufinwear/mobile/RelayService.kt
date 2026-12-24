package dev.rufinwear.mobile

import com.google.android.gms.tasks.Task
import com.google.android.gms.wearable.WearableListenerService
import dev.rufinwear.protocol.Problem
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.Wire
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.async
import kotlinx.coroutines.tasks.asTask
import kotlinx.serialization.SerializationException

/** Answers the watch. Nothing here outlives the requests: the relay stops following Rufin once the watch stops asking. */
class RelayService : WearableListenerService() {
    override fun onRequest(nodeId: String, path: String, request: ByteArray): Task<ByteArray>? {
        if (path != Wire.PATH) return null
        val app = application as App
        return app.scope.async {
            val reply = try {
                val asked = Wire.request(request)
                if (asked is Request.Watch) { app.store.watchVersion = asked.version; versions[nodeId] = asked.version }
                app.relay.handle(asked)
            } catch (_: SerializationException) {
                Reply.Failed(Problem.Failed, "Update Rufin Wear on the phone and on the watch")
            }
            if ((versions[nodeId] ?: 0) >= Wire.PACKS_FROM) Wire.pack(reply) else Wire.encode(reply)
        }.asTask()
    }

    private companion object {
        /** The version of the app on each watch that asked, as it told. */
        val versions = ConcurrentHashMap<String, Int>()
    }
}
