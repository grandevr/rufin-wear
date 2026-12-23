package dev.rufinwear.wear

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.wear.ambient.AmbientLifecycleObserver
import dev.rufinwear.wear.ui.RemoteApp
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model by viewModels<RemoteModel> {
        viewModelFactory { initializer { RemoteModel(WearLink(applicationContext), Settings(applicationContext)) } }
    }
    private var ambient by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycle.addObserver(AmbientLifecycleObserver(this, object : AmbientLifecycleObserver.AmbientLifecycleCallback {
            override fun onEnterAmbient(ambientDetails: AmbientLifecycleObserver.AmbientDetails) { ambient = true }
            override fun onExitAmbient() { ambient = false }
        }))
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { model.follow { ambient } } }
        setContent { RemoteApp(model, ambient) }
    }
}
