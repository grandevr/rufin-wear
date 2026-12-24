package dev.rufinwear.mobile

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.HashingSink
import okio.blackholeSink
import okio.buffer
import okio.sink
import okio.source

/** A published version. [app] is the phone app in it, which carries the watch app of the same version. */
data class Release(val version: String, val app: Download?)
data class Download(val url: String, val size: Long, val sha256: String?)

/** Where looking for a newer version, and getting it, stands. */
sealed interface Update {
    data object Unchecked : Update
    data object Checking : Update
    data object Current : Update
    data object NotChecked : Update
    /** [problem] is why getting it failed the last time. */
    data class Available(val release: Release, val problem: String? = null) : Update
    data class Loading(val release: Release, val percent: Int) : Update
    /** [shown] once Android was asked to install it. */
    data class Loaded(val release: Release, val file: File, val shown: Boolean = false) : Update
}

/** Finds newer versions among the releases on GitHub, and gets them for Android to install. */
class Updates(private val context: Context, private val scope: CoroutineScope, private val latest: String = LATEST) {
    private val state = MutableStateFlow<Update>(Update.Unchecked)
    val progress: StateFlow<Update> = state.asStateFlow()

    val version: String = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    private val folder = File(context.cacheDir, "updates")
    private val http by lazy { OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build() }
    private var checked: Long? = null

    /** Looks for a newer version, unless it did a short while ago. */
    fun checkIfDue() {
        if (checked?.let { SystemClock.elapsedRealtime() - it < PAUSE } != true) check()
    }

    fun check() {
        if (state.value is Update.Checking || state.value is Update.Loading) return
        state.value = Update.Checking
        scope.launch(Dispatchers.IO) {
            state.value = try {
                val release = read(get(latest).use { it.body.string() })
                checked = SystemClock.elapsedRealtime()
                if (newer(release.version, version)) Update.Available(release) else Update.Current.also { folder.deleteRecursively() }
            } catch (failure: Exception) {
                Log.w(TAG, "Could not look for updates", failure)
                Update.NotChecked
            }
        }
    }

    fun load(release: Release) {
        val app = release.app ?: return
        if (state.value is Update.Loading) return
        state.value = Update.Loading(release, 0)
        scope.launch(Dispatchers.IO) {
            state.value = try { Update.Loaded(release, fetch(release, app)) } catch (failure: Exception) {
                Log.w(TAG, "Could not get the update", failure)
                folder.deleteRecursively()
                Update.Available(release, if (failure is Damaged) "The download was damaged. Try again." else "The download didn't finish. Check your connection and try again.")
            }
        }
    }

    private fun fetch(release: Release, app: Download): File {
        folder.deleteRecursively()
        folder.mkdirs()
        val file = File(folder, "rufin-wear.apk")
        get(app.url).use { answer ->
            file.sink().buffer().use { out ->
                val source = answer.body.source()
                var done = 0L
                while (true) {
                    val read = source.read(out.buffer, 64 * 1024)
                    if (read < 0) break
                    out.emitCompleteSegments()
                    done += read
                    state.value = Update.Loading(release, (done * 100 / app.size.coerceAtLeast(1)).toInt().coerceAtMost(100))
                }
            }
        }
        // Android checks who signed it; this is for a download that broke on the way.
        if (file.length() != app.size || app.sha256 != null && app.sha256 != sha256(file)) throw Damaged()
        return file
    }

    /** What opens Android's installer for [loaded]. */
    fun install(loaded: Update.Loaded): Intent {
        state.compareAndSet(loaded, loaded.copy(shown = true))
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(FileProvider.getUriForFile(context, "${context.packageName}.updates", loaded.file), "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun get(url: String): Response {
        val answer = http.newCall(Request.Builder().url(url).header("User-Agent", "Rufin Wear").build()).execute()
        if (!answer.isSuccessful) { answer.close(); throw IOException("$url answered ${answer.code}") }
        return answer
    }

    private class Damaged : IOException("Not what was published")

    @Serializable private class Published(@SerialName("tag_name") val tag: String, val assets: List<Asset> = emptyList())
    @Serializable private class Asset(val name: String, val size: Long, @SerialName("browser_download_url") val url: String, val digest: String? = null)

    companion object {
        /** The page of the newest version, for a browser. */
        const val PAGE = "https://github.com/grandevr/rufin-wear/releases/latest"
        private const val LATEST = "https://api.github.com/repos/grandevr/rufin-wear/releases/latest"
        private const val TAG = "RufinWear"
        private const val PAUSE = 60 * 60 * 1000L
        private val json = Json { ignoreUnknownKeys = true }

        internal fun read(answer: String): Release = json.decodeFromString<Published>(answer).let { published ->
            Release(published.tag.removePrefix("v"), published.assets.firstOrNull { it.name == "rufin-wear-phone.apk" }
                ?.let { Download(it.url, it.size, it.digest?.takeIf { d -> d.startsWith("sha256:") }?.substringAfter(':')) })
        }

        /** Compares by number, so that 0.10 comes after 0.9. */
        internal fun newer(version: String, than: String): Boolean {
            fun parts(text: String) = text.split('.').map { part -> part.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
            val (one, other) = parts(version) to parts(than)
            for (place in 0 until maxOf(one.size, other.size)) {
                val difference = (one.getOrElse(place) { 0 }).compareTo(other.getOrElse(place) { 0 })
                if (difference != 0) return difference > 0
            }
            return false
        }

        internal fun sha256(file: File): String = HashingSink.sha256(blackholeSink()).let { sink ->
            file.source().buffer().use { it.readAll(sink) }
            sink.hash.hex()
        }
    }
}
