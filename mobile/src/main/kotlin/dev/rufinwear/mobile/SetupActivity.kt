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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import dev.rufinwear.relay.NotSignedIn
import dev.rufinwear.relay.Unreachable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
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
    data class Ready(val name: String) : Watch
    data class WithoutApp(val name: String) : Watch
    data object None : Watch
}

class SetupActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(if (isSystemInDarkTheme()) Dark else Light) {
                Surface(Modifier.fillMaxSize()) { Screen(application as App, ::openRufin, ::openHelp) }
            }
        }
    }

    private fun openHelp() {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(HELP))) }
    }

    private fun openRufin() {
        val rufin = (application as App).host.rufin
        val open = rufin?.let(packageManager::getLaunchIntentForPackage)
            ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://rufin.app/download"))
        runCatching { startActivity(open) }
    }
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

private suspend fun findWatch(app: App): Watch = try {
    val ready = Wearable.getCapabilityClient(app).getCapability(Wire.WATCH_CAPABILITY, CapabilityClient.FILTER_ALL).await().nodes.firstOrNull()
    if (ready != null) Watch.Ready(ready.displayName)
    else Wearable.getNodeClient(app).connectedNodes.await().firstOrNull()?.let { Watch.WithoutApp(it.displayName) } ?: Watch.None
} catch (failure: Exception) {
    if (failure is CancellationException) throw failure
    // This phone has no Wear OS support, as one that never had a watch.
    Watch.None
}

@Composable
private fun Screen(app: App, openRufin: () -> Unit, openHelp: () -> Unit) {
    var setup by remember { mutableStateOf<Setup>(Setup.Checking) }
    var watch by remember { mutableStateOf<Watch>(Watch.Checking) }
    var port by rememberSaveable { mutableStateOf(app.store.port.toString()) }
    var round by remember { mutableIntStateOf(0) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, round) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // What it woke Rufin for ends with this screen; a watch that asks holds Rufin by itself.
            try { while (true) { setup = check(app); delay(1_500) } } finally { app.relay.releaseIfIdle() }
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
    SetupScreen(setup, watch, port, { typed ->
        port = typed.filter(Char::isDigit).take(5)
        port.toIntOrNull()?.takeIf { it in 1..65535 }?.let { app.store.port = it; round++ }
    }, openRufin, openHelp)
}

@Composable
fun SetupScreen(setup: Setup, watch: Watch, port: String, onPort: (String) -> Unit, openRufin: () -> Unit, openHelp: () -> Unit) {
    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Rufin Wear", style = MaterialTheme.typography.headlineMedium)
            Text("Connects your watch to Rufin on this phone.", color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                is Watch.WithoutApp -> Step("Rufin Wear isn't on your watch yet", "${watch.name} is connected. You can install the watch app from this phone with Wear Installer 2, or from a computer. " +
                    "This changes by itself once the app is there.") { Button(openHelp) { Text("How to install it") } }
                Watch.None -> Step("No watch connected", "Check that your Wear OS watch is on, nearby and paired with this phone.")
            }
        }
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

private const val HELP = "https://freepoc.org/wear-installer-2-help-page/"
private val Light = lightColorScheme(primary = Color(0xFF7A3E6B), onPrimary = Color.White)
private val Dark = darkColorScheme(primary = Color(0xFFF6D9A8), onPrimary = Color(0xFF3A2440))
