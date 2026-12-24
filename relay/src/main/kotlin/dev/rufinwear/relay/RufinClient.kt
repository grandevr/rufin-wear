package dev.rufinwear.relay

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** How this app is signed in to Rufin's Controller. */
@Serializable
sealed interface SignIn {
    /** A browser session, which Quick Connect gives. [cookie] is `name=value`. */
    @Serializable data class Session(val cookie: String, val csrf: String) : SignIn

    /** The Controller's access token. */
    @Serializable data class Token(val token: String) : SignIn
}

/** Where the sign-in is kept. */
interface SignInStore {
    var signIn: SignIn?
    val address: String
}

class NotSignedIn : IOException("Not signed in to Rufin")
class Unreachable(cause: Throwable) : IOException("Rufin does not answer", cause)
class Refused(val code: Int, message: String) : IOException(message)

/** Quick Connect while it waits for its code to be approved in Rufin, and once it was. */
sealed interface Approval {
    data class Waiting(val code: String, val seconds: Int) : Approval
    data object Approved : Approval
}

/** Rufin's HTTP API, which its Controller serves; `GET /api` on a running Rufin documents each route. */
class RufinClient(private val store: SignInStore) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()
    private val streaming = http.newBuilder().readTimeout(0, TimeUnit.SECONDS).build()

    suspend fun get(path: String, vararg query: Pair<String, Any?>): JsonObject =
        json(call(request(path, query)))

    suspend fun post(path: String, body: JsonElement): JsonObject =
        json(call(request(path).newBuilder().post(body.toString().toRequestBody(JSON)).build()))

    suspend fun bytes(path: String, vararg query: Pair<String, Any?>): ByteArray? = try {
        call(request(path, query)).use { withContext(Dispatchers.IO) { it.body.bytes() } }
    } catch (refused: Refused) {
        if (refused.code == 404) null else throw refused
    }

    /** The data of each server-sent event named [event] on [path], until the connection ends. */
    fun events(path: String, event: String): Flow<String> = flow {
        val call = streaming.newCall(request(path))
        coroutineScope {
            // A quiet stream holds its reader until the connection is closed, so that has to happen as soon as nobody follows it.
            val closer = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { call.cancel() } }
            call.await().checked().use { response ->
                val source = response.body.source()
                var name = ""
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = try {
                        source.readUtf8Line()
                    } catch (failure: IOException) {
                        currentCoroutineContext().ensureActive()
                        throw Unreachable(failure)
                    } ?: break
                    when {
                        line.startsWith("event:") -> name = line.substring(6).trim()
                        line.startsWith("data:") && name == event -> emit(line.substring(5))
                        line.isEmpty() -> name = ""
                    }
                }
            }
            closer.cancel()
        }
    }.flowOn(Dispatchers.IO)

    private var pendingCookie: String? = null

    /** Asks for a Quick Connect code, or whether the one it gave was approved. */
    suspend fun quickConnect(): Approval {
        val request = Request.Builder().url(url("/session/quick-connect")).header("User-Agent", AGENT)
            .apply { pendingCookie?.let { header("Cookie", it) } }.build()
        val response = newCall(request)
        val cookies = response.headers("Set-Cookie").map { it.substringBefore(';') }
        val answer = json(response.checked())
        val csrf = answer.text("csrf")
        if (csrf != null) {
            val session = cookies.firstOrNull { "session" in it.substringBefore('=') && it.substringAfter('=').isNotEmpty() }
                ?: throw IOException("Rufin approved the code without a session")
            store.signIn = SignIn.Session(session, csrf)
            pendingCookie = null
            return Approval.Approved
        }
        cookies.firstOrNull { "quick-connect" in it }?.let { pendingCookie = it }
        return Approval.Waiting(answer.text("code").orEmpty(), answer.long("seconds")?.toInt() ?: 0)
    }

    private fun url(path: String): HttpUrl = (store.address.trimEnd('/') + path).toHttpUrl()

    private fun request(path: String, query: Array<out Pair<String, Any?>> = emptyArray()): Request {
        val url = url(path).newBuilder().apply {
            query.forEach { (name, value) -> if (value != null) addQueryParameter(name, value.toString()) }
        }.build()
        val builder = Request.Builder().url(url).header("User-Agent", AGENT).header("Accept", "application/json")
        when (val signIn = store.signIn) {
            null -> throw NotSignedIn()
            is SignIn.Token -> builder.header("Authorization", "Bearer ${signIn.token}")
            is SignIn.Session -> builder.header("Cookie", signIn.cookie).header("X-Rufin-CSRF", signIn.csrf)
        }
        return builder.build()
    }

    private suspend fun call(request: Request) = newCall(request).checked()

    private suspend fun newCall(request: Request): Response = http.newCall(request).await()

    private suspend fun json(response: Response): JsonObject = response.use {
        val text = withContext(Dispatchers.IO) { it.body.string() }
        if (text.isBlank()) JsonObject(emptyMap()) else Json.parseToJsonElement(text) as? JsonObject ?: JsonObject(emptyMap())
    }

    private fun Response.checked(): Response {
        if (isSuccessful) return this
        val message = use {
            runCatching { (Json.parseToJsonElement(it.body.string()) as JsonObject).text("error") }.getOrNull()
        }
        if (code == 401) throw NotSignedIn()
        throw Refused(code, message ?: "Rufin answered $code")
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { waiting ->
        waiting.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) =
                waiting.resume(response) { _, late, _ -> late.close() }

            override fun onFailure(call: Call, e: IOException) {
                if (waiting.isActive) waiting.resumeWithException(Unreachable(e))
            }
        })
    }

    companion object {
        /** Rufin lists the sessions by this name up to the slash. */
        const val AGENT = "RufinWear/1"
        const val DEFAULT_ADDRESS = "http://127.0.0.1:1717"
        private val JSON = "application/json".toMediaType()
    }
}

internal fun Throwable.rethrowCancellation() { if (this is CancellationException) throw this }

internal fun JsonObject.value(name: String): JsonElement? = this[name]?.takeIf { it !is JsonNull }
