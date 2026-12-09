package com.nightwatch.noise.ui

import com.nightwatch.noise.util.interfaceText
import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nightwatch.noise.App
import com.nightwatch.noise.core.RecordMode
import com.nightwatch.noise.core.RecordingSchedule
import com.nightwatch.noise.util.NetworkUtils
import com.nightwatch.noise.core.ServicePhase
import com.nightwatch.noise.core.Settings
import com.nightwatch.noise.service.RecorderControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.content.pm.PackageManager
import java.io.File

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val graph = App.graph(application)

    val settings: StateFlow<Settings> = graph.settings.state
    val phase: StateFlow<ServicePhase> = graph.hub.phase
    val scheduleReady = graph.hub.scheduleReady
    val currentFile: StateFlow<String?> = graph.hub.currentFile
    val segmentStartedAt: StateFlow<Long?> = graph.hub.segmentStartedAt
    val segmentDurationSec: StateFlow<Int> = graph.hub.segmentDurationSec
    val noiseDb: StateFlow<Float?> = graph.hub.noiseDb
    val lastNoiseEvent = graph.hub.lastNoiseEvent
    val audioSource: StateFlow<String?> = graph.hub.audioSource
    val videoInfo: StateFlow<String?> = graph.hub.videoInfo
    val ntfy = graph.hub.ntfy
    val localUrl: StateFlow<String?> = graph.hub.localUrl
    val battery = graph.hub.battery
    val storage = graph.hub.storage
    val lastError: StateFlow<String?> = graph.hub.lastError
    val serverError: StateFlow<String?> = graph.hub.serverError
    val pendingAutoStart = graph.hub.pendingAutoStart
    val retryAt = graph.hub.retryAt

    private val _batteryOptimized = MutableStateFlow(false)
    val batteryOptimized: StateFlow<Boolean> = _batteryOptimized.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _permissionRequest = MutableStateFlow<List<String>?>(null)
    val permissionRequest: StateFlow<List<String>?> = _permissionRequest.asStateFlow()

    val isRecording: Boolean
        get() = phase.value == ServicePhase.RECORDING || phase.value == ServicePhase.STARTING

    val isBusy: Boolean
        get() = phase.value == ServicePhase.STARTING || phase.value == ServicePhase.STOPPING

    val serviceRunning: Boolean
        get() = phase.value != ServicePhase.STOPPED

    /** Обновляет то, что нельзя подписать через Flow: оптимизацию батареи и занятое место. */
    fun refreshPowerState() {
        val app: Application = getApplication()
        val pm = app.getSystemService(PowerManager::class.java)
        _batteryOptimized.value = pm?.isIgnoringBatteryOptimizations(app.packageName) ?: true
        viewModelScope.launch(Dispatchers.IO) {
            val policy = graph.settings.state.value.storageLimit
            graph.hub.storage.value = graph.storage.usage(policy)
        }
    }

    fun toggleRecording() {
        if (isRecording || phase.value == ServicePhase.STOPPING) stopRecording() else requestRecordingStart()
    }

    fun requestRecordingStart() {
        val missing = permissionsNeeded()
        if (missing.isEmpty()) {
            startRecordingNow()
        } else {
            _permissionRequest.value = missing
        }
    }

    fun clearPermissionRequest() {
        _permissionRequest.value = null
    }

    fun onPermissionsResult(result: Map<String, Boolean>) {
        val critical = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        val essentialGranted = result.filterKeys { it in critical }.values.all { it }
        if (essentialGranted) {
            startRecordingNow()
        } else {
            _message.value = interfaceText("Recording needs microphone access and, for video, camera access", "Без доступа к микрофону и камере запись невозможна")
        }
    }

    private fun startRecordingNow() {
        if (settings.value.recordingSchedule.enabled) RecorderControl.applySchedule(getApplication())
        else RecorderControl.startRecording(getApplication())
    }

    fun saveRecordingSchedule(transform: (RecordingSchedule) -> RecordingSchedule) {
        var valid = true
        val saved = graph.settings.updateRecordingSchedule { current ->
            transform(current).also { valid = it.isValid() }
        }
        if (!saved) {
            _message.value = if (valid) interfaceText("Could not save the recording schedule", "Не удалось сохранить расписание")
                else interfaceText("Start and stop times must differ", "Время начала и окончания должно различаться")
            return
        }
        if (settings.value.recordingSchedule.enabled || serviceRunning) RecorderControl.applySchedule(getApplication())
    }

    fun stopRecording() = RecorderControl.stopRecording(getApplication())

    fun stopService() {
        RecorderControl.stopService(getApplication())
        _message.value = interfaceText("Stopping the service and web server", "Служба и веб-сервер будут остановлены")
    }

    /** Какие разрешения нужны для старта записи с текущими настройками. */
    fun permissionsNeeded(): List<String> {
        val app: Application = getApplication()
        fun missing(permission: String) =
            ContextCompat.checkSelfPermission(app, permission) != PackageManager.PERMISSION_GRANTED
        val result = ArrayList<String>()
        if (missing(Manifest.permission.RECORD_AUDIO)) result += Manifest.permission.RECORD_AUDIO
        if (graph.settings.state.value.recordMode == RecordMode.VIDEO_AUDIO && missing(Manifest.permission.CAMERA)) {
            result += Manifest.permission.CAMERA
        }
        if (Build.VERSION.SDK_INT >= 33 && missing(Manifest.permission.POST_NOTIFICATIONS)) {
            result += Manifest.permission.POST_NOTIFICATIONS
        }
        return result
    }

    fun update(transform: (Settings) -> Settings) {
        val before = graph.settings.state.value
        graph.settings.update(transform)
        val after = graph.settings.state.value
        // Служба читает настройки при старте; если она уже работает — сообщаем ей об изменении
        if (graph.hub.phase.value != ServicePhase.STOPPED) {
            RecorderControl.settingsChanged(getApplication(), before.requiresEngineRestart(after))
        }
    }

    fun requestIgnoreBatteryOptimizations(activity: Activity) {
        runCatching {
            activity.startActivity(
                Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${activity.packageName}"),
                ),
            )
        }.onFailure { _message.value = interfaceText("Could not open battery settings: ${it.message}", "Не удалось открыть настройки батареи: ${it.message}") }
    }

    fun consumeMessage() {
        _message.value = null
    }

    /** «Отправить тестовое уведомление»: явное действие пользователя, поэтому работает и при выключенном тумблере. */
    fun sendTestNotification() {
        viewModelScope.launch(Dispatchers.IO) {
            val current = graph.settings.state.value
            val url = NetworkUtils.serverUrl(getApplication(), current.serverPort)
            if (!graph.notifier.sendTest(current, url)) _message.value = interfaceText("Enter a valid topic name first", "Сначала задайте корректное имя топика")
        }
    }

    /** Каталог архива — чтобы показать путь пользователю. */
    val recordingsDirectory: File get() = graph.storage.directory
}
