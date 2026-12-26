package dev.rufinwear.mobile

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.graphics.scale
import dev.rufinwear.relay.Host
import dev.rufinwear.relay.MusicServer
import dev.rufinwear.relay.MusicSignIn
import dev.rufinwear.relay.MusicStore
import dev.rufinwear.relay.PhoneVolume
import dev.rufinwear.relay.Relay
import dev.rufinwear.relay.RufinClient
import dev.rufinwear.relay.SignIn
import dev.rufinwear.relay.SignInStore
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json

/** Holds the one relay, which the service answers from and the setup screen signs in. */
class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val store by lazy { Preferences(this) }
    val client by lazy { RufinClient(store) }
    val host by lazy { AndroidHost(this) }
    val version by lazy { packageManager.getPackageInfo(packageName, 0).longVersionCode.toInt() }
    val installer by lazy { WatchInstaller(this, scope, installed = { store.watchVersion = version },
        // Older versions didn't note it, but most watches with the app got it from here.
        known = { store.watchLetIn || store.watchVersion != 0 }, letIn = { store.watchLetIn = true }) }
    val updates by lazy { Updates(this, scope) }
    val songs by lazy { PhoneSongs(this) }
    val music by lazy { MusicServer(client, store, File(cacheDir, "songs"), scope, songs) }
    val relay by lazy { Relay(client, host, scope, music) }
}

class Preferences(context: Context) : SignInStore, MusicStore {
    private val file = context.getSharedPreferences("rufin", Context.MODE_PRIVATE)
    override var signIn: SignIn?
        get() = file.getString("sign-in", null)?.let { runCatching { Json.decodeFromString<SignIn>(it) }.getOrNull() }
        set(value) = file.edit { if (value == null) remove("sign-in") else putString("sign-in", Json.encodeToString<SignIn>(value)) }

    override var musicSignIns: List<MusicSignIn>
        // Up to 0.8 there was one, of Navidrome.
        get() = file.getString("music-sign-ins", null)?.let { runCatching { Json.decodeFromString<List<MusicSignIn>>(it) }.getOrNull() }
            ?: listOfNotNull(file.getString("music-sign-in", null)?.let { runCatching { Json.decodeFromString<MusicSignIn>(it) }.getOrNull() })
        set(value) = file.edit { remove("music-sign-in"); putString("music-sign-ins", Json.encodeToString(value)) }

    /** Rufin's Controller port, which its settings can change. */
    var port: Int
        get() = file.getInt("port", 1717)
        set(value) = file.edit { putInt("port", value) }

    /** The version of the watch app that asked last; zero before one that tells it did. */
    var watchVersion: Int
        get() = file.getInt("watch-version", 0)
        set(value) { if (value != watchVersion) file.edit { putInt("watch-version", value) } }

    /** Whether a watch ever let this phone in over wireless debugging. */
    var watchLetIn: Boolean
        get() = file.getBoolean("watch-let-in", false)
        set(value) { if (value != watchLetIn) file.edit { putBoolean("watch-let-in", value) } }
    override val address get() = "http://127.0.0.1:$port"
}

class AndroidHost(private val context: Context) : Host {
    private val bound = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
        override fun onServiceDisconnected(name: ComponentName?) = Unit

        // Rufin was updated or force stopped: this binding never comes back, the next one does.
        override fun onBindingDied(name: ComponentName?) = release()
    }
    private var binding = false

    /** The installed Rufin; the stable one when both are. */
    val rufin: String? get() = PACKAGES.firstOrNull {
        runCatching { context.packageManager.getPackageInfo(it, 0) }.isSuccess
    }
    override val rufinInstalled get() = rufin != null

    /** Rufin's media service, which media browsers such as Android Auto bind, starts all of Rufin with it, the
     *  Controller included. */
    @Synchronized
    override fun wake() {
        val rufin = rufin ?: return
        if (binding) return
        val service = Intent("androidx.media3.session.MediaLibraryService").setClassName(rufin, "app.rufin.rufin.RufinService")
        binding = true
        try {
            if (!context.bindService(service, bound, Context.BIND_AUTO_CREATE)) Log.w(TAG, "Rufin's service did not bind")
        } catch (refused: SecurityException) { Log.w(TAG, "Rufin could not be started", refused) }
    }

    @Synchronized
    override fun release() {
        if (!binding) return
        binding = false
        // Android asks for the unbind even after a bind it refused.
        runCatching { context.unbindService(bound) }
    }

    override val volume: PhoneVolume = object : PhoneVolume {
        private val audio = context.getSystemService(AudioManager::class.java)
        private val steps = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        private fun read() = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / steps
        private val now = MutableStateFlow(read())
        override val level: StateFlow<Float> get() = now.also { it.value = read() }

        init {
            ContextCompat.registerReceiver(context, object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) { now.value = read() }
            }, IntentFilter("android.media.VOLUME_CHANGED_ACTION").apply {
                // Headphones have a volume of their own.
                addAction("android.media.STREAM_DEVICES_CHANGED_ACTION")
            }, ContextCompat.RECEIVER_EXPORTED)
        }

        override fun set(level: Float) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, (level * steps).roundToInt(), 0)
            now.value = read()
        }
    }

    override fun shrink(image: ByteArray, size: Int): ByteArray? {
        val picture = BitmapFactory.decodeByteArray(image, 0, image.size) ?: return null
        val scale = (size.toFloat() / maxOf(picture.width, picture.height)).coerceAtMost(1f)
        val small = picture.scale((picture.width * scale).roundToInt().coerceAtLeast(1), (picture.height * scale).roundToInt().coerceAtLeast(1))
        return ByteArrayOutputStream().also { small.compress(if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP, 82, it) }.toByteArray()
    }

    companion object {
        private const val TAG = "RufinWear"
        private val PACKAGES = listOf("app.rufin.rufin", "app.rufin.rufin.Nightly")
    }
}
