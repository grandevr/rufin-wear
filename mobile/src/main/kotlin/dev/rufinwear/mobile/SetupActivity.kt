package dev.rufinwear.mobile

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import dev.rufinwear.protocol.Wire
import dev.rufinwear.relay.Approval
import dev.rufinwear.relay.MusicTrouble
import dev.rufinwear.relay.NotSignedIn
import dev.rufinwear.relay.Unreachable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/** What stands between the watch and Rufin, in the order it is dealt with. */
sealed interface Setup {
    data object Checking : Setup
    data object NoRufin : Setup
    data object NoController : Setup
    data class Approve(val code: String) : Setup
    data class Ready(val device: String) : Setup
    data class Broken(val message: String) : Setup
}

/** The watch's side: whether one is there and has the watch app. */
sealed interface Watch {
    data object Checking : Watch
    data class Ready(val name: String, val app: WatchApp = WatchApp.Unknown) : Watch
    data class WithoutApp(val name: String) : Watch
    data object None : Watch
}

/** The watch app's version next to this app's, which has to be the same. */
enum class WatchApp { Unknown, Older, Same, Newer }

class SetupActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(if (isSystemInDarkTheme()) Dark else Light) {
                Surface(Modifier.fillMaxSize()) { Screen(application as App, ::openRufin, ::open) }
            }
        }
    }

    private fun openRufin() {
        val rufin = (application as App).host.rufin
        val open = rufin?.let(packageManager::getLaunchIntentForPackage)
            ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://rufin.app/download"))
        open(open)
    }

    private fun open(intent: Intent) { runCatching { startActivity(intent) } }
}

private suspend fun check(app: App): Setup {
    if (!app.host.rufinInstalled) return Setup.NoRufin
    return try {
        if (app.store.signIn == null) when (val approval = app.client.quickConnect()) {
            is Approval.Waiting -> return Setup.Approve(approval.code)
            Approval.Approved -> Unit
        }
        val connect = app.client.get("/api/connect")
        Setup.Ready(connect["settings"]?.let { (it as? kotlinx.serialization.json.JsonObject)?.get("name") }
            ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }.orEmpty())
    } catch (_: NotSignedIn) {
        // Removed in Rufin, or its access token was made anew: ask again.
        app.store.signIn = null
        Setup.Checking
    } catch (_: Unreachable) {
        app.host.wake()
        Setup.NoController
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        Setup.Broken(failure.message.orEmpty())
    }
}

/** A watch app from before 0.5.0 doesn't tell its version, and one that has not asked yet may be any. */
private fun watchApp(app: App): WatchApp = app.store.watchVersion.let {
    when {
        it == 0 -> WatchApp.Unknown
        it < app.version -> WatchApp.Older
        it > app.version -> WatchApp.Newer
        else -> WatchApp.Same
    }
}

private suspend fun findWatch(app: App): Watch = try {
    val ready = Wearable.getCapabilityClient(app).getCapability(Wire.WATCH_CAPABILITY, CapabilityClient.FILTER_ALL).await().nodes.firstOrNull()
    if (ready != null) Watch.Ready(ready.displayName, watchApp(app))
    else Wearable.getNodeClient(app).connectedNodes.await().firstOrNull()?.let { Watch.WithoutApp(it.displayName) } ?: Watch.None
} catch (failure: Exception) {
    if (failure is CancellationException) throw failure
    // This phone has no Wear OS support, as one that never had a watch.
    Watch.None
}

@Composable
private fun Screen(app: App, openRufin: () -> Unit, open: (Intent) -> Unit) {
    var setup by remember { mutableStateOf<Setup>(Setup.Checking) }
    var watch by remember { mutableStateOf<Watch>(Watch.Checking) }
    var port by rememberSaveable { mutableStateOf(app.store.port.toString()) }
    var round by remember { mutableIntStateOf(0) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, round) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // What it woke Rufin for ends with this screen; a watch that asks holds Rufin by itself.
            try { while (true) { setup = check(app); delay(if (setup is Setup.Ready) 5_000 else 1_500) } } finally { app.relay.releaseIfIdle() }
        }
    }
    LaunchedEffect(owner) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                watch = findWatch(app)
                delay(5_000)
            }
        }
    }
    var music by remember { mutableStateOf<Music>(Music.Unknown) }
    var signing by remember { mutableStateOf<SigningIn>(SigningIn.Idle) }
    val scope = rememberCoroutineScope()
    val ready = setup is Setup.Ready
    LaunchedEffect(owner, ready) {
        if (ready) owner.repeatOnLifecycle(Lifecycle.State.STARTED) { music = findMusic(app) }
    }
    val update by app.updates.progress.collectAsState()
    LaunchedEffect(owner) { owner.repeatOnLifecycle(Lifecycle.State.STARTED) { app.updates.checkIfDue() } }
    // Once by itself; the button is there for when it was dismissed.
    LaunchedEffect(update) { (update as? Update.Loaded)?.takeIf { !it.shown }?.let { open(app.updates.install(it)) } }
    SetupScreen(setup, watch, port, { typed ->
        port = typed.filter(Char::isDigit).take(5)
        port.toIntOrNull()?.takeIf { it in 1..65535 }?.let { app.store.port = it; round++ }
    }, openRufin, app.installer.progress.collectAsState().value, app.installer::start,
        app.updates.version, update, music, signing, onSignIn = { address, user, password ->
            val source = (music as? Music.SignedOut)?.id
            if (source != null && signing != SigningIn.Working) {
                signing = SigningIn.Working
                scope.launch {
                    signing = try { app.music.signIn(source, address, user, password); music = findMusic(app); SigningIn.Idle } catch (failure: MusicTrouble) {
                        SigningIn.Failed(failure.message.orEmpty().ifEmpty { "Nothing answers at that address. Check it, and that your phone can reach it." })
                    }
                }
            }
        }, onSignOut = { app.music.signOut(); scope.launch { music = findMusic(app) } }) {
        when (val now = update) {
            is Update.Available -> if (now.release.app != null) app.updates.load(now.release) else open(Intent(Intent.ACTION_VIEW, Uri.parse(Updates.PAGE)))
            is Update.Loaded -> open(app.updates.install(now))
            else -> app.updates.check()
        }
    }
}

@Composable
fun SetupScreen(setup: Setup, watch: Watch, port: String, onPort: (String) -> Unit, openRufin: () -> Unit,
    install: Install = Install.Idle, onInstall: (code: String, address: String) -> Unit = { _, _ -> },
    version: String = "", update: Update = Update.Unchecked, music: Music = Music.Unknown, signing: SigningIn = SigningIn.Idle,
    onSignIn: (address: String, user: String, password: String) -> Unit = { _, _, _ -> }, onSignOut: () -> Unit = {}, onUpdate: () -> Unit = {}) {
    val waiting = update is Update.Available || update is Update.Loading || update is Update.Loaded
    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Rufin Wear", style = MaterialTheme.typography.headlineMedium)
            Text("Connects your watch to Rufin on this phone.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (waiting) UpdateStep(watch, version, update, onUpdate)
            when (setup) {
                Setup.Checking -> Step("Looking for Rufin…", "")
                Setup.NoRufin -> Step("Install Rufin", "Rufin isn't on this phone yet.") { Button(openRufin) { Text("Get Rufin") } }
                Setup.NoController -> {
                    Step("Turn on Rufin's Controller", "In Rufin, open the Controller page in the settings and switch on Enable Controller. " +
                        "“Allow remote connections” can stay off.") { Button(openRufin) { Text("Open Rufin") } }
                    OutlinedTextField(port, onPort, label = { Text("Controller port") }, singleLine = true,
                        supportingText = { Text("Change it only if Rufin shows another one.") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                }
                is Setup.Approve -> Step("Approve this app in Rufin", "In Rufin, on the Controller page, tap Approve next to Quick Connect and enter this code.") {
                    Code(setup.code)
                    Button(openRufin) { Text("Open Rufin") }
                }
                is Setup.Ready -> Step("Connected to Rufin", if (setup.device.isEmpty()) "Your watch can control it." else "Your watch can control “${setup.device}” and the devices in its Rufin Connect profile.")
                is Setup.Broken -> Step("Rufin reported a problem", setup.message) { Button(openRufin) { Text("Open Rufin") } }
            }
            when (watch) {
                Watch.Checking -> Step("Looking for your watch…", "")
                is Watch.Ready -> Step("Watch ready", "Open Rufin Wear on ${watch.name}.")
                is Watch.WithoutApp -> Step("Rufin Wear isn't on your watch yet", "${watch.name} is connected. Install the watch app below. This changes by itself once the app is there.")
                Watch.None -> Step("No watch connected", "Check that your Wear OS watch is on, nearby and paired with this phone.")
            }
            if (setup is Setup.Ready) MusicStep(music, signing, onSignIn, onSignOut)
            if (watch !is Watch.Checking) InstallStep(watch, waiting, install, onInstall)
            if (!waiting) UpdateStep(watch, version, update, onUpdate)
        }
    }
}

/** The sign-in to the server the watch's own songs come from. Of use only for offline listening, so it stays small until it is opened. */
sealed interface Music {
    /** Rufin isn't ready, or has no music yet. */
    data object Unknown : Music
    data class Unsupported(val source: String) : Music
    data class SignedOut(val id: String, val source: String, val address: String, val user: String) : Music
    data class SignedIn(val source: String, val user: String) : Music
}

/** What the sign-in form is up to. */
sealed interface SigningIn {
    data object Idle : SigningIn
    data object Working : SigningIn
    data class Failed(val reason: String) : SigningIn
}

private suspend fun findMusic(app: App): Music = try {
    val source = app.music.source()
    val signIn = app.store.musicSignIn
    when {
        source == null -> Music.Unknown
        !source.supported -> Music.Unsupported(source.name)
        signIn?.source == source.id -> Music.SignedIn(source.name, signIn.user)
        else -> Music.SignedOut(source.id, source.name, source.address, source.user)
    }
} catch (failure: Exception) {
    if (failure is CancellationException) throw failure
    Music.Unknown
}

@Composable
private fun MusicStep(music: Music, signing: SigningIn, signIn: (address: String, user: String, password: String) -> Unit, signOut: () -> Unit) {
    if (music == Music.Unknown) return
    val title = "Listen without your phone"
    if (music is Music.Unsupported) return Step(title, "Saving songs to your watch works with Navidrome and other Subsonic servers. Rufin plays from “${music.source}” now, which isn't one.")
    if (music is Music.SignedIn) return Step(title, "Your watch can save songs from “${music.source}”, signed in as ${music.user}. On the watch, hold an album, playlist or song and choose Save to watch.") {
        TextButton(signOut) { Text("Sign out") }
    }
    val found = music as Music.SignedOut
    var opened by rememberSaveable { mutableStateOf(false) }
    var address by rememberSaveable(found.address) { mutableStateOf(found.address) }
    var user by rememberSaveable(found.user) { mutableStateOf(found.user) }
    // Not saveable: it would be written to disk.
    val password = remember { TextFieldState() }
    Step(title, "Save songs to your watch and play them there through your headphones. For that, sign in to “${found.source}” once.") {
        if (!opened) { Button({ opened = true }) { Text("Set up") }; return@Step }
        val working = signing == SigningIn.Working
        OutlinedTextField(address, { address = it }, Modifier.fillMaxWidth(), enabled = !working, label = { Text("Server address") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
        OutlinedTextField(user, { user = it }, Modifier.fillMaxWidth(), enabled = !working, label = { Text("Username") }, singleLine = true)
        OutlinedSecureTextField(password, Modifier.fillMaxWidth(), enabled = !working, label = { Text("Password") },
            supportingText = { Text("The password itself isn't stored.") })
        if (signing is SigningIn.Failed) Text(signing.reason, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        Button({ signIn(address, user, password.text.toString()) }, enabled = !working && address.isNotBlank() && user.isNotBlank() && password.text.isNotEmpty()) { Text(if (working) "Signing in…" else "Sign in") }
    }
}

/** The versions of both apps, and the way to a newer one. The watch app comes with the phone app. */
@Composable
private fun UpdateStep(watch: Watch, version: String, update: Update, onUpdate: () -> Unit) {
    val newest = when (update) {
        is Update.Available -> update.release
        is Update.Loading -> update.release
        is Update.Loaded -> update.release
        else -> null
    }
    val onWatch = when (watch) {
        Watch.Checking, Watch.None -> "no watch connected"
        is Watch.WithoutApp -> "not installed"
        is Watch.Ready -> when (watch.app) {
            WatchApp.Same -> version
            WatchApp.Older -> "older than the phone app"
            WatchApp.Newer -> "newer than the phone app"
            WatchApp.Unknown -> "open it on your watch to see its version"
        }
    }
    Step(if (newest == null) "Updates" else "Rufin Wear ${newest.version} is available", "Phone app: $version\nWatch app: $onWatch") {
        val text = MaterialTheme.typography.bodyMedium
        if (newest != null) Text("Update the phone app first. Then open it again to update the watch app.", style = text)
        when (update) {
            Update.Unchecked, Update.Checking -> Text("Checking for updates…", style = text)
            Update.Current -> Text(if ((watch as? Watch.Ready)?.app == WatchApp.Older) "The phone app is up to date. Update the watch app above." else "You have the latest version.", style = text)
            Update.NotChecked -> Text("Couldn't check for updates. Try again later.", style = text)
            is Update.Available -> {
                update.problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = text) }
                Button(onUpdate) { Text(if (update.release.app != null) "Update phone app" else "Open download page") }
            }
            is Update.Loading -> Text("Downloading… ${update.percent}%", style = text)
            is Update.Loaded -> {
                Text("Android may ask you to allow installs from Rufin Wear.", style = text)
                Button(onUpdate) { Text("Install") }
            }
        }
        if (update == Update.Current || update == Update.NotChecked) TextButton(onUpdate) { Text("Check for updates") }
    }
}

/** Puts the watch app on the watch. Open where it is needed, and one tap away otherwise; a newer phone app comes first. */
@Composable
private fun InstallStep(watch: Watch, waiting: Boolean, install: Install, start: (code: String, address: String) -> Unit) {
    val needed = watch is Watch.WithoutApp || (watch as? Watch.Ready)?.app == WatchApp.Older && !waiting
    var opened by rememberSaveable { mutableStateOf(false) }
    var code by rememberSaveable { mutableStateOf("") }
    var address by rememberSaveable { mutableStateOf("") }
    val updates = watch is Watch.Ready
    if (!needed && !opened && install == Install.Idle) {
        TextButton({ opened = true }) { Text(if (updates) "Reinstall or update the watch app" else "Install the watch app") }
        return
    }
    // What it asked for last stays on the screen while it works on it.
    var need by rememberSaveable { mutableStateOf<Need?>(null) }
    LaunchedEffect(install) {
        when (install) {
            is Install.Working -> Unit
            is Install.Asks -> { need = install.need; if (install.fresh) { code = ""; address = "" } }
            else -> { need = null; code = ""; address = "" }
        }
    }
    val working = install is Install.Working
    val action = if (updates) "Update" else "Install"
    val done = install == Install.Done
    Step("$action the watch app", when {
        done -> "Done. Open Rufin Wear on your watch. You can turn Wireless debugging off again."
        need == null -> "1. On the watch, open Settings, Developer options, and turn on Wireless debugging. If there are no Developer options, open Settings, About watch, Versions, and tap Build number seven times.\n\n" +
            "2. Put your phone and watch on the same Wi-Fi and tap $action. If a pairing code is needed, you're asked for it then."
        need == Need.Address -> "If trying again doesn't help, type the IP address and port that the watch shows under Wireless debugging."
        need == Need.AddressOncePaired -> "Your watch is paired. Now go back one screen on the watch and type the IP address and port you see there."
        else -> "Your watch needs to be paired with this phone once. On the watch, under Wireless debugging, tap Pair new device and type the code it shows."
    }) {
        val asksCode = need == Need.Code || need == Need.CodeAndAddress
        val asksAddress = need != null && need != Need.Code
        if (install is Install.Asks) install.problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        if (asksCode) OutlinedTextField(code, { typed -> code = typed.filter(Char::isDigit).take(6) }, Modifier.fillMaxWidth(), enabled = !working, label = { Text("Pairing code") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        if (asksAddress) OutlinedTextField(address, { address = it }, Modifier.fillMaxWidth(), enabled = !working, label = { Text("IP address and port") }, singleLine = true,
            supportingText = if (asksCode) { { Text("The one next to the code. Leave it empty to search again.") } } else null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
        if (done) TextButton({ start("", "") }) { Text("$action again") }
        else Button({ start(code, address) }, enabled = !working && (!asksCode || code.length == 6)) {
            Text(when { asksCode -> "Pair and ${action.lowercase()}"; need == Need.Address && address.isBlank() -> "Try again"; else -> action })
        }
        // Should the watch's refusal get lost on the way.
        if (need == Need.Address && !working) TextButton({ need = Need.Code; address = "" }) { Text("Enter a pairing code") }
        if (install is Install.Working) Text(install.step, style = MaterialTheme.typography.bodyMedium)
        if (install is Install.Failed) Text(install.reason, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Code(code: String) {
    val context = androidx.compose.ui.platform.LocalContext.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(code.chunked(3).joinToString(" "), style = MaterialTheme.typography.displaySmall, fontFamily = FontFamily.Monospace)
        TextButton({
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Quick Connect", code))
        }) { Text("Copy") }
    }
}

@Composable
private fun Step(title: String, text: String, action: @Composable () -> Unit = {}) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (text.isNotEmpty()) Text(text, style = MaterialTheme.typography.bodyMedium)
            action()
        }
    }
}

private val Light = lightColorScheme(primary = Color(0xFF7A3E6B), onPrimary = Color.White)
private val Dark = darkColorScheme(primary = Color(0xFFF6D9A8), onPrimary = Color(0xFF3A2440))
