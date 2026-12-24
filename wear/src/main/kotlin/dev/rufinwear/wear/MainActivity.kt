package dev.rufinwear.wear

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.wear.ambient.AmbientLifecycleObserver
import dev.rufinwear.wear.ui.RemoteApp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model by viewModels<RemoteModel> {
        viewModelFactory { initializer { (application as App).run {
            // What was left to do when the watch was turned off or the app was updated.
            lifecycleScope.launch(Dispatchers.Default) { saved.ready(); if (saved.contents.value.busy && !saver.running) SaveWork.start(this@run) }
            RemoteModel(WearLink(this), settings, Pins(this), OnWatch(saved, player, saver.progress, File(cacheDir, "covers"), { if (!saver.running) SaveWork.start(this) }))
        } } }
    }
    private val ambient = MutableStateFlow(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycle.addObserver(AmbientLifecycleObserver(this, object : AmbientLifecycleObserver.AmbientLifecycleCallback {
            override fun onEnterAmbient(ambientDetails: AmbientLifecycleObserver.AmbientDetails) { ambient.value = true }
            override fun onExitAmbient() { ambient.value = false }
        }))
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { model.follow(ambient) } }
        setContent { RemoteApp(model, ambient.collectAsState().value) }
    }
}
