package com.nightwatch.noise

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.nightwatch.noise.core.Settings
import com.nightwatch.noise.core.RecordMode
import com.nightwatch.noise.service.RecorderControl
import com.nightwatch.noise.ui.BlackScreen
import com.nightwatch.noise.ui.MainScreen
import com.nightwatch.noise.ui.MainViewModel
import com.nightwatch.noise.ui.SettingsScreen
import com.nightwatch.noise.ui.theme.NightWatchTheme
import com.nightwatch.noise.util.NetworkUtils

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Чёрные системные панели со светлыми иконками — интерфейс всегда тёмный
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.Transparent.toArgb()),
            navigationBarStyle = SystemBarStyle.dark(Color.Transparent.toArgb()),
        )
        setContent {
            NightWatchTheme { NightWatchApp() }
        }
    }

    override fun onResume() {
        super.onResume()
        val graph = App.graph(this)
        val settings = graph.settings.state.value
        graph.hub.localUrl.value = NetworkUtils.serverUrl(this, settings.serverPort)
        graph.hub.uiVisible.value = true
        // После перезагрузки или обновления Android 11+ не даёт камеру и микрофон службе, запущенной из фона.
        // Приложение теперь на экране — продолжаем запись.
        if (hasRecordingPermissions(settings)) {
            if (settings.recordingSchedule.enabled && !graph.hub.scheduleReady.value) {
                RecorderControl.applySchedule(this)
            } else if (!settings.recordingSchedule.enabled && graph.hub.pendingAutoStart.value) {
                RecorderControl.startRecording(this)
            }
        }
    }

    override fun onPause() {
        App.graph(this).hub.uiVisible.value = false
        super.onPause()
    }

    private fun hasRecordingPermissions(settings: Settings): Boolean {
        fun granted(permission: String) =
            ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        val mic = granted(Manifest.permission.RECORD_AUDIO)
        val camera = settings.recordMode == RecordMode.AUDIO_ONLY || granted(Manifest.permission.CAMERA)
        return mic && camera
    }
}

@Composable
fun NightWatchApp(vm: MainViewModel = viewModel()) {
    val permissionRequest by vm.permissionRequest.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var blackScreen by rememberSaveable { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result -> vm.onPermissionsResult(result) }

    LaunchedEffect(permissionRequest) {
        val missing = permissionRequest ?: return@LaunchedEffect
        vm.clearPermissionRequest()
        permissionLauncher.launch(missing.toTypedArray())
    }
    LaunchedEffect(message) {
        message?.let {
            snackbarHostState.showSnackbar(it)
            vm.consumeMessage()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refreshPowerState() }

    BackHandler(enabled = blackScreen) { blackScreen = false }
    BackHandler(enabled = showSettings) { showSettings = false }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        Scaffold(
            containerColor = Color.Black,
            snackbarHost = { SnackbarHost(snackbarHostState) },
        ) { _ ->
            if (showSettings) {
                SettingsScreen(vm, onBack = { showSettings = false })
            } else {
                MainScreen(
                    vm = vm,
                    onOpenSettings = { showSettings = true },
                    onBlackScreen = { blackScreen = true },
                )
            }
        }
        if (blackScreen) BlackScreen(onUnlock = { blackScreen = false })
    }
}
