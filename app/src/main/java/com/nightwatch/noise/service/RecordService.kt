package com.nightwatch.noise.service

import android.Manifest
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.nightwatch.noise.App
import com.nightwatch.noise.BuildConfig
import com.nightwatch.noise.Graph
import com.nightwatch.noise.core.RecordMode
import com.nightwatch.noise.core.RecordingSchedule
import com.nightwatch.noise.core.RecorderHub
import com.nightwatch.noise.core.RecordingKind
import com.nightwatch.noise.core.ServicePhase
import com.nightwatch.noise.core.Settings
import com.nightwatch.noise.recorder.CameraSessionException
import com.nightwatch.noise.recorder.RecordEngine
import com.nightwatch.noise.server.BatteryDto
import com.nightwatch.noise.server.DeviceDto
import com.nightwatch.noise.server.NtfyDto
import com.nightwatch.noise.server.NoiseEventDto
import com.nightwatch.noise.server.ServerDto
import com.nightwatch.noise.server.StartResult
import com.nightwatch.noise.server.StatusDto
import com.nightwatch.noise.server.StorageDto
import com.nightwatch.noise.server.ScheduleDto
import com.nightwatch.noise.server.WebApiDeps
import com.nightwatch.noise.server.WebControl
import com.nightwatch.noise.server.WebServer
import com.nightwatch.noise.util.BatteryMonitor
import com.nightwatch.noise.util.Fmt
import com.nightwatch.noise.util.NetworkUtils
import com.nightwatch.noise.util.interfaceText
import kotlinx.coroutines.flow.update
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.time.LocalTime

/**
 * Foreground-служба: держит запись, веб-сервер, wake/wifi-локи и уведомление, пока живёт.
 *
 * Два режима (tier):
 *  - **RECORDING** — тип `microphone`, с `camera` в режиме видео, работает конвейер записи;
 *  - **WEB** — тип `specialUse`, запись остановлена, но веб-архив доступен (нужен для дистанционного старта).
 *
 * Вся работа с движком и сервером идёт через один однопоточный исполнитель [engineExecutor], поэтому
 * старт/стоп/перезапуски никогда не пересекаются. Команды приходят Intent'ами (UI, уведомление, загрузка).
 */
class RecordService : Service() {
    private enum class Tier { NONE, WEB, RECORDING }

    private lateinit var graph: Graph
    private val hub: RecorderHub get() = graph.hub

    private val mainHandler = Handler(Looper.getMainLooper())
    private val engineExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "NW-Service") }

    // --- только на engineExecutor ---
    private var engine: RecordEngine? = null
    private var webServer: WebServer? = null

    @Volatile
    private var serverPort: Int = -1

    @Volatile
    private var recordingDesired = false

    /** Системой за службой закреплено право на камеру и микрофон: её запускали с экрана приложения или кнопкой уведомления. */
    @Volatile
    private var recordTrusted = false

    @Volatile
    private var tier = Tier.NONE

    @Volatile
    private var activeKind: RecordingKind? = null

    private var videoDisabled = false
    private var videoSizeAttempt = 0
    private var consecutiveFailures = 0

    /** Только debug-сборка: порог шума из intent-экстры, чтобы проверить цепочку пиков на эмуляторе без микрофона. */
    @Volatile
    private var debugNoiseThresholdDb: Int? = null

    private var restartRunnable: Runnable? = null
    private var stableRunnable: Runnable? = null
    private var scheduleWasEnabled = false
    private var closingService = false
    private val scheduleTick = Runnable { refreshSchedule() }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wifiLockMode = -1
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var lastNotificationAt = 0L
    private var lastPeakText: String? = null
    private var lastPeakAt = 0L
    private val notificationRunnable = Runnable {
        lastNotificationAt = System.currentTimeMillis()
        postNotification()
    }

    private var lastStorageFreeBytes = Long.MAX_VALUE
    private var storagePushInFlight = false
    private var nextStoragePushAttemptAt = 0L
    private val storageCheck = object : Runnable {
        override fun run() {
            if (tier == Tier.NONE) return
            engineExecutor.execute {
                val directory = storage.directory
                if (directory.isDirectory) {
                    val freeBytes = directory.usableSpace
                    mainHandler.post { if (tier != Tier.NONE) updateStorageWarning(freeBytes) }
                }
            }
            mainHandler.postDelayed(this, STORAGE_CHECK_INTERVAL_MS)
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_ON || intent.action == Intent.ACTION_SCREEN_OFF) {
                applyWifiLock()
            }
            if (graph.settings.state.value.recordingSchedule.enabled) refreshSchedule()
        }
    }

    private val control: WebControl = object : WebControl {
        override fun status(): StatusDto = buildStatus()

        // Методы службы названы иначе (handle…), чем у интерфейса: одноимённые вызовы из этого объекта
        // разрешались бы в самих себя и бесконечно ставили бы задания в очередь главного потока
        // Решение принимает главный поток, где живут все команды записи, и браузер ждёт его:
        // иначе веб-интерфейс ответил бы «Запись запущена» записи, которую система запретила
        override fun startRecording(): StartResult {
            if (!hasRecordingPermissions(graph.settings.state.value)) return StartResult.NO_PERMISSION
            return onMainThread {
                if (graph.settings.state.value.recordingSchedule.enabled) StartResult.SCHEDULE_ENABLED else remoteStart()
            } ?: StartResult.UNAVAILABLE
        }

        override fun stopRecording(): Boolean = onMainThread {
            if (graph.settings.state.value.recordingSchedule.enabled) false else {
                handleStopRecording()
                true
            }
        } ?: false

        override fun updateSchedule(schedule: RecordingSchedule): ScheduleDto? = onMainThread {
            if (closingService || !graph.settings.updateRecordingSchedule { schedule }) return@onMainThread null
            refreshSchedule()
            scheduleStatus()
        }

        override fun sendTestNotification(): Boolean =
            graph.notifier.sendTest(graph.settings.state.value, hub.localUrl.value)
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate() {
        super.onCreate()
        graph = App.graph(this)
        Notifications.createChannels(this)
        BatteryMonitor.start(this, hub)
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
        networkCallback = NetworkUtils.watch(this, { graph.settings.state.value.serverPort }) { url ->
            hub.localUrl.value = url
            updateNotification()
        }
        hub.localUrl.value = NetworkUtils.serverUrl(this, graph.settings.state.value.serverPort)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val previous = tier
        val trigger = triggerOf(action, intent)
        val scheduled = graph.settings.state.value.recordingSchedule.enabled
        // Право службы на камеру и микрофон система закрепляет в момент startForegroundService(): кто запустил
        // службу сейчас и шла ли запись до гибели процесса — решает, можно ли будет писать
        val startsService = action == ACTION_START_RECORDING || action == ACTION_START_WEB || action == ACTION_APPLY_SCHEDULE || action == null
        if (startsService && (previous == Tier.NONE || trigger != StartTrigger.SYSTEM)) {
            val wasRecording = action == null && (if (scheduled) graph.settings.scheduleArmed
                else graph.settings.recordingDesired && !graph.settings.recordingDeferred)
            recordTrusted = CaptureAccess.startGrantsTrust(trigger, hub.uiVisible.value, recordTrusted, wasRecording)
        }
        val startingCapture = !scheduled && (action == ACTION_START_RECORDING || (action == null && graph.settings.recordingDesired))
        // Команда записи сама поднимает нужный тип службы. При остановке тип меняется после закрытия файла.
        if (previous == Tier.NONE && !startingCapture) {
            tier = enterForeground(Tier.WEB)
        }

        when (action) {
            ACTION_START_RECORDING -> if (scheduled) refreshSchedule() else requestRecording(trigger, intent)
            ACTION_STOP_RECORDING -> if (previous == Tier.NONE) stopServiceCompletely() else {
                if (scheduled) {
                    graph.settings.updateRecordingSchedule { it.copy(enabled = false) }
                    refreshSchedule()
                } else handleStopRecording()
            }
            ACTION_START_WEB -> if (!recordingDesired) startWebOnly()
            ACTION_SETTINGS_CHANGED -> {
                applySettings(intent?.getBooleanExtra(EXTRA_RESTART_ENGINE, false) == true)
                if (scheduled) refreshSchedule()
            }
            ACTION_APPLY_SCHEDULE -> {
                if (previous == Tier.NONE) startWebOnly()
                refreshSchedule()
            }
            ACTION_STOP_SERVICE -> stopServiceCompletely()
            null -> if (startingCapture) requestRecording(StartTrigger.RESTART, null) else startWebOnly()
        }
        if (scheduled && (action == null || action == ACTION_START_WEB)) refreshSchedule()
        if (previous == Tier.NONE && tier != Tier.NONE) mainHandler.post(storageCheck)
        updateNotification()
        return START_STICKY
    }

    override fun onDestroy() {
        recordingDesired = false
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(screenReceiver) }
        networkCallback?.let { cb -> runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } }
        networkCallback = null

        // Дожидаемся финализации текущего файла — иначе сегмент останется без moov-atom и не будет читаться
        engineExecutor.execute {
            stopEngine()
            webServer?.stop()
            webServer = null
        }
        engineExecutor.shutdown()
        runCatching { engineExecutor.awaitTermination(4, TimeUnit.SECONDS) }
        releaseLocks()
        BatteryMonitor.stop(this)
        hub.phase.value = ServicePhase.STOPPED
        hub.scheduleReady.value = false
        tier = Tier.NONE
        super.onDestroy()
    }

    // ------------------------------------------------------------------ foreground state

    /** Поднимает службу в foreground с типом, соответствующим режиму. Возвращает реально достигнутый режим. */
    private fun enterForeground(target: Tier): Tier {
        return try {
            ServiceCompat.startForeground(this, Notifications.MAIN_ID, buildNotification(), foregroundType(target))
            acquireLocks()
            target
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot enter foreground tier $target", t)
            if (target == Tier.RECORDING) {
                // Android 14+ здесь отказывает, если у приложения нет права на камеру/микрофон (например, служба
                // запущена после перезагрузки). Вызывающая команда отложит запись и оставит веб-архив.
                try {
                    ServiceCompat.startForeground(this, Notifications.MAIN_ID, buildNotification(), foregroundType(Tier.WEB))
                    acquireLocks()
                    return Tier.WEB
                } catch (t2: Throwable) {
                    Log.e(TAG, "Cannot enter web tier either, stopping", t2)
                }
            }
            stopSelf()
            Tier.NONE
        }
    }

    private fun foregroundType(target: Tier): Int {
        if (Build.VERSION.SDK_INT < 34) return ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
        return when (target) {
            Tier.RECORDING -> if (graph.settings.state.value.recordMode == RecordMode.VIDEO_AUDIO) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }
    }

    private fun hasRecordingPermissions(settings: Settings): Boolean {
        fun granted(permission: String) =
            ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        val mic = granted(Manifest.permission.RECORD_AUDIO)
        val camera = settings.recordMode == RecordMode.AUDIO_ONLY || granted(Manifest.permission.CAMERA)
        return mic && camera
    }

    // ------------------------------------------------------------------ locks

    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NightWatch:recording")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            Log.i(TAG, "Partial wake lock acquired")
        }
        applyWifiLock()
    }

    /**
     * Wi-Fi не должен засыпать вместе с экраном: иначе веб-архив недоступен, а push в ntfy не уходит.
     * Пока экран горит — low-latency, в погашенном — high-perf (low-latency в фоне не действует).
     */
    private fun applyWifiLock() {
        if (tier == Tier.NONE) return
        val wifi = applicationContext.getSystemService(WifiManager::class.java) ?: return
        val screenOn = getSystemService(PowerManager::class.java)?.isInteractive == true
        val mode = if (screenOn && Build.VERSION.SDK_INT >= 29) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        if (wifiLock != null && wifiLockMode == mode) return
        releaseWifiLock()
        try {
            wifiLock = wifi.createWifiLock(mode, "NightWatch:wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
            wifiLockMode = mode
            Log.i(TAG, "Wi-Fi lock acquired, mode=$mode")
        } catch (t: Throwable) {
            Log.w(TAG, "Wi-Fi lock unavailable", t)
        }
    }

    private fun releaseWifiLock() {
        wifiLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wifiLock = null
        wifiLockMode = -1
    }

    private fun releaseLocks() {
        wakeLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wakeLock = null
        releaseWifiLock()
    }

    // ------------------------------------------------------------------ commands (main thread)

    private fun scheduleStatus(): ScheduleDto = graph.settings.state.value.recordingSchedule.let {
        ScheduleDto(it.enabled, it.startMinute, it.endMinute, hub.scheduleReady.value)
    }

    private fun refreshSchedule() {
        mainHandler.removeCallbacks(scheduleTick)
        if (tier == Tier.NONE || closingService) return
        val settings = graph.settings.state.value
        val schedule = settings.recordingSchedule
        val wasEnabled = scheduleWasEnabled
        scheduleWasEnabled = schedule.enabled
        val ready = schedule.enabled && recordTrusted && hasRecordingPermissions(settings)
        hub.scheduleReady.value = ready
        if (graph.settings.scheduleArmed != ready) graph.settings.scheduleArmed = ready
        if (!schedule.enabled) {
            if (wasEnabled) handleStopRecording()
            return
        }

        if (ready && schedule.shouldRecord(LocalTime.now())) {
            if (requestRecording(StartTrigger.SCHEDULE, null) != StartResult.STARTED) {
                recordTrusted = false
                hub.scheduleReady.value = false
                graph.settings.scheduleArmed = false
                handleStopRecording()
            }
        } else if (recordingDesired || hub.pendingAutoStart.value || graph.settings.recordingDesired) {
            handleStopRecording()
        }
        mainHandler.postDelayed(scheduleTick, 60_000L - Math.floorMod(System.currentTimeMillis(), 60_000L))
        updateNotification()
    }

    /** Источник команды — из intent-экстры; без неё (например, запуск из adb) — «система», самый строгий случай. */
    private fun triggerOf(action: String?, intent: Intent?): StartTrigger {
        if (action == null) return StartTrigger.RESTART
        val name = intent?.getStringExtra(EXTRA_TRIGGER) ?: return StartTrigger.SYSTEM
        return StartTrigger.entries.firstOrNull { it.name == name } ?: StartTrigger.SYSTEM
    }

    /** Поднимает службу в режим записи, если она ещё не в нём. False — система отказала, служба осталась веб-сервером. */
    private fun enterRecordingTier(): Boolean {
        if (tier != Tier.RECORDING) tier = enterForeground(Tier.RECORDING)
        return tier == Tier.RECORDING
    }

    /** Команда «записывать» из браузера (главный поток). */
    private fun remoteStart(): StartResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE && hub.uiVisible.value && !recordTrusted) {
            // Android 11–13: право на камеру и микрофон система закрепляет за службой в момент startForegroundService().
            // Отправляем команду сами себе, пока приложение на экране: иначе служба, когда-то запущенная из фона
            // (после загрузки телефона), останется без этого права и будет писать тишину
            ContextCompat.startForegroundService(this, startIntent(StartTrigger.REMOTE))
            return StartResult.STARTED
        }
        return requestRecording(StartTrigger.REMOTE, null)
    }

    private fun startIntent(trigger: StartTrigger): Intent =
        Intent(this, RecordService::class.java).setAction(ACTION_START_RECORDING).putExtra(EXTRA_TRIGGER, trigger.name)

    /**
     * Команда «записывать» из любого источника ([StartTrigger]). Идемпотентна: если запись уже идёт,
     * запускается или ждёт перезапуска после сбоя, повторная команда ничего не меняет — без этой проверки
     * второй старт (двойное нажатие, автозапуск поверх уже работающей службы) оставлял фазу «подготовка» навсегда.
     */
    private fun requestRecording(trigger: StartTrigger, intent: Intent?): StartResult {
        if (recordingDesired && !hub.pendingAutoStart.value) return StartResult.STARTED
        val settings = graph.settings.state.value
        if (!hasRecordingPermissions(settings)) {
            if (tier == Tier.NONE) tier = enterForeground(Tier.WEB)
            hub.pendingAutoStart.value = true
            hub.lastError.value = interfaceText("Open NightWatch and grant microphone or camera access", "Нет разрешения на микрофон или камеру — откройте приложение")
            hub.phase.value = ServicePhase.WEB_ONLY
            if (tier == Tier.RECORDING) tier = enterForeground(Tier.WEB)
            updateNotification()
            return StartResult.NO_PERMISSION
        }
        if (CaptureAccess.isBackgroundStartBlocked(trigger, hub.uiVisible.value, recordTrusted) || !enterRecordingTier()) {
            deferRecording()
            return StartResult.BLOCKED_BY_SYSTEM
        }
        val wasDeferred = hub.pendingAutoStart.value
        hub.pendingAutoStart.value = false
        graph.settings.setRecordingRequest(desired = true)
        if (recordingDesired) {
            // Запись была отложена, а теперь источник команды даёт право на камеру и микрофон (приложение
            // открылось или нажали уведомление): движка нет, запускаем его заново
            if (wasDeferred) resumeWithForegroundAccess()
            return StartResult.STARTED
        }
        hub.retryAt.value = null
        recordingDesired = true
        consecutiveFailures = 0
        videoDisabled = false
        videoSizeAttempt = 0
        hub.lastError.value = null
        cancelRestart()
        acquireLocks()
        hub.phase.value = ServicePhase.STARTING
        updateNotification()

        val debug = intent?.takeIf { BuildConfig.DEBUG }
        val debugSegmentSeconds = debug?.getIntExtra(EXTRA_DEBUG_SEGMENT_SECONDS, 0) ?: 0
        debugNoiseThresholdDb = debug?.takeIf { it.hasExtra(EXTRA_DEBUG_NOISE_THRESHOLD_DB) }?.getIntExtra(EXTRA_DEBUG_NOISE_THRESHOLD_DB, 0)
        engineExecutor.execute {
            startServer()
            reconcileEngine(debugSegmentSeconds)
        }
        return StartResult.STARTED
    }

    /**
     * Запись запрошена, но права на камеру и микрофон нет. Движок не запускаем: служба, поднятая из фона,
     * пишет тишину, а экран и уведомление показывали бы «идёт запись». Остаюсь веб-сервером и жду команду
     * из приложения или уведомления — они такое право дают.
     */
    private fun deferRecording() {
        if (tier == Tier.NONE) tier = enterForeground(Tier.WEB)
        recordingDesired = true
        graph.settings.setRecordingRequest(desired = true, deferred = true)
        hub.pendingAutoStart.value = true
        hub.retryAt.value = null
        cancelRestart()
        hub.lastError.value = BLOCKED_MESSAGE
        hub.phase.value = ServicePhase.WEB_ONLY
        updateNotification()
        engineExecutor.execute {
            stopEngine()
            startServer()
        }
    }

    /** Выполняет [block] в главном потоке службы и дожидается результата не дольше [MAIN_SYNC_TIMEOUT_MS]. */
    private fun <T> onMainThread(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val result = AtomicReference<T?>()
        val latch = CountDownLatch(1)
        mainHandler.post {
            result.set(block())
            latch.countDown()
        }
        return if (latch.await(MAIN_SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS)) result.get() else null
    }

    /** Служба без записи: поднимает веб-архив, чтобы запись можно было запустить дистанционно. */
    private fun startWebOnly() {
        hub.phase.value = ServicePhase.WEB_ONLY
        updateNotification()
        engineExecutor.execute { startServer() }
    }

    /** Продолжает отложенную запись от источника, который дал право на камеру и микрофон: движок запускается заново. */
    private fun resumeWithForegroundAccess() {
        hub.lastError.value = null
        cancelRestart()
        consecutiveFailures = 0
        videoSizeAttempt = 0
        videoDisabled = false
        hub.phase.value = ServicePhase.STARTING
        updateNotification()
        engineExecutor.execute {
            stopEngine()
            reconcileEngine(0)
        }
    }

    private fun handleStopRecording() {
        recordingDesired = false
        graph.settings.setRecordingRequest(desired = false)
        hub.pendingAutoStart.value = false
        hub.retryAt.value = null
        hub.lastError.value = null
        cancelRestart()
        val wasActive = activeKind != null || hub.phase.value == ServicePhase.STARTING
        if (!wasActive) {
            hub.phase.value = ServicePhase.WEB_ONLY
            leaveRecordingTier()
            updateNotification()
            return
        }
        hub.phase.value = ServicePhase.STOPPING
        updateNotification()
        engineExecutor.execute {
            stopEngine()
            mainHandler.post {
                if (recordingDesired) return@post // за время остановки снова нажали «старт»
                hub.phase.value = ServicePhase.WEB_ONLY
                hub.currentFile.value = null
                hub.segmentStartedAt.value = null
                // Тип «камера|микрофон» сбрасываем только теперь: пока движок останавливался, они ещё использовались
                leaveRecordingTier()
                updateNotification()
            }
        }
    }

    /** Служба остаётся работать как веб-сервер, но больше не заявляет камеру и микрофон. */
    private fun leaveRecordingTier() {
        if (tier == Tier.RECORDING) tier = enterForeground(Tier.WEB)
    }

    private fun stopServiceCompletely() {
        closingService = true
        mainHandler.removeCallbacks(scheduleTick)
        graph.settings.scheduleArmed = false
        if (graph.settings.state.value.recordingSchedule.enabled) {
            graph.settings.updateRecordingSchedule { it.copy(enabled = false) }
        }
        recordingDesired = false
        graph.settings.setRecordingRequest(desired = false)
        hub.pendingAutoStart.value = false
        cancelRestart()
        hub.retryAt.value = null
        hub.phase.value = ServicePhase.STOPPING
        engineExecutor.execute {
            stopEngine()
            webServer?.stop()
            webServer = null
            serverPort = -1
            mainHandler.post {
                releaseLocks()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun applySettings(restartEngine: Boolean) {
        val settings = graph.settings.state.value
        if (restartEngine && tier == Tier.RECORDING && Build.VERSION.SDK_INT >= 34 && hasRecordingPermissions(settings)) {
            tier = enterForeground(Tier.RECORDING)
            if (tier != Tier.RECORDING) deferRecording()
        }
        graph.auth.resetSessions()
        graph.notifier.resetCooldown()
        engineExecutor.execute {
            when {
                !settings.serverEnabled -> if (webServer != null) {
                    webServer?.stop()
                    webServer = null
                    serverPort = -1
                }
                webServer == null || serverPort != settings.serverPort -> startServer()
            }
            storage.limitPolicy = settings.storageLimit
            if (restartEngine && recordingDesired && engine != null) {
                stopEngine()
                reconcileEngine(0)
            } else {
                hub.storage.value = storage.usage(settings.storageLimit)
            }
        }
    }

    // ------------------------------------------------------------------ engine (engineExecutor only)

    private val storage get() = graph.storage

    private fun startServer() {
        val settings = graph.settings.state.value
        if (!settings.serverEnabled) return
        if (webServer != null && webServer?.isRunning == true && serverPort == settings.serverPort) return
        webServer?.stop()
        webServer = null
        serverPort = -1
        hub.serverError.value = null
        val deps = WebApiDeps(storage, control, graph.auth, graph.webIndexHtml)
        val server = WebServer(deps)
        try {
            server.start(settings.serverPort)
            webServer = server
            serverPort = settings.serverPort
            Log.i(TAG, "Web server listening on 0.0.0.0:$serverPort")
        } catch (t: Throwable) {
            Log.e(TAG, "Web server failed to start on port ${settings.serverPort}", t)
            hub.serverError.value = interfaceText("Port ${settings.serverPort} is unavailable: ${t.message ?: t.javaClass.simpleName}", "Порт ${settings.serverPort} недоступен: ${t.message ?: t.javaClass.simpleName}")
        }
        mainHandler.post {
            hub.localUrl.value = NetworkUtils.serverUrl(this, settings.serverPort)
            updateNotification()
        }
    }

    /** Приводит состояние движка в соответствие с желаемым: хочет записи и движка нет — запускает; не хочет — останавливает. */
    private fun reconcileEngine(debugSegmentSeconds: Int) {
        if (!recordingDesired || tier != Tier.RECORDING || hub.pendingAutoStart.value) {
            stopEngine()
            return
        }
        if (engine != null) return
        graph.cameraFraming.releaseCamera()
        val settings = graph.settings.state.value
        val canUseVideo = settings.recordMode != RecordMode.VIDEO_AUDIO || hasRecordingPermissions(settings)
        if (!canUseVideo) hub.lastError.value = interfaceText("Camera permission is missing. Recording audio only.", "Нет разрешения на камеру — ведётся только звук")
        val segmentSeconds = if (debugSegmentSeconds > 0) debugSegmentSeconds else settings.segmentMinutes * 60
        storage.limitPolicy = settings.storageLimit
        runCatching { storage.scan() }.onFailure { Log.w(TAG, "Storage scan failed", it) }
        val newEngine = RecordEngine(
            context = this,
            settings = debugNoiseThresholdDb?.let { settings.copy(noiseThresholdDb = it) } ?: settings,
            segmentDurationMs = segmentSeconds * 1000L,
            storage = storage,
            hub = hub,
            io = graph.ioExecutor,
            onNoise = ::handleNoise,
            onSegmentStarted = { _, _ -> updateNotification() },
            onSegmentFinished = { _, _ -> },
            onFault = { t -> onEngineFault(t) },
            allowVideo = !videoDisabled && canUseVideo,
            videoSizeAttempt = videoSizeAttempt,
        )
        try {
            // lastError не сбрасываем здесь: сообщение «видео не завелось, пишем звук» должно пережить перезапуск
            newEngine.start()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start recording engine", t)
            newEngine.releaseQuietly()
            hub.phase.value = ServicePhase.WEB_ONLY
            scheduleRestart(t)
            return
        }
        engine = newEngine
        activeKind = newEngine.activeKind
        hub.segmentDurationSec.value = segmentSeconds
        hub.phase.value = ServicePhase.RECORDING
        scheduleStabilityCheck()
        updateNotification()
    }

    /** @param faulted движок остановлен из-за сбоя: сегмент без видео-кадров тогда не сохраняется */
    private fun stopEngine(faulted: Boolean = false) {
        val current = engine ?: return
        engine = null
        activeKind = null
        hub.segmentDurationSec.value = 0
        stableRunnable?.let(mainHandler::removeCallbacks)
        try {
            current.stop(interrupted = faulted)
        } catch (t: Throwable) {
            Log.w(TAG, "Engine stop failed, releasing quietly", t)
            current.releaseQuietly()
        }
        hub.storage.value = storage.usage(graph.settings.state.value.storageLimit)
    }

    /** Сбой в рабочем потоке (камера, энкодер, муксер): гасим движок и перезапускаем с нарастающей паузой. */
    private fun onEngineFault(t: Throwable) {
        Log.e(TAG, "Recording engine fault", t)
        engineExecutor.execute {
            if (engine == null) return@execute
            stopEngine(faulted = true)
            if (recordingDesired) scheduleRestart(t)
        }
    }

    private fun scheduleRestart(cause: Throwable) {
        consecutiveFailures++
        if (cause is CameraSessionException) videoSizeAttempt++ // HAL не принял этот размер — при перезапуске возьмём следующий
        val delay = minOf(RESTART_BASE_MS shl (consecutiveFailures - 1).coerceIn(0, 6), RESTART_MAX_MS)
        val settings = graph.settings.state.value
        if (consecutiveFailures >= FAILURES_BEFORE_AUDIO_ONLY && !videoDisabled && settings.recordMode == RecordMode.VIDEO_AUDIO) {
            videoDisabled = true
            hub.lastError.value = interfaceText("Video failed after $consecutiveFailures attempts. Recording audio only (${cause.message}).", "Видео не завелось после $consecutiveFailures попыток — ведётся только звук (${cause.message})")
        }
        hub.phase.value = ServicePhase.WEB_ONLY
        hub.retryAt.value = System.currentTimeMillis() + delay
        Log.w(TAG, "Restarting recording in ${delay / 1000} s (failure #$consecutiveFailures)")
        cancelRestart()
        restartRunnable = Runnable { engineExecutor.execute { reconcileEngine(0) } }.also {
            mainHandler.postDelayed(it, delay)
        }
        updateNotification()
    }

    private fun cancelRestart() {
        restartRunnable?.let { mainHandler.removeCallbacks(it) }
        restartRunnable = null
        hub.retryAt.value = null
    }

    /** Минута без сбоев — счётчики ошибок обнуляются, видео снова разрешено. */
    private fun scheduleStabilityCheck() {
        stableRunnable?.let(mainHandler::removeCallbacks)
        stableRunnable = Runnable {
            consecutiveFailures = 0
            videoSizeAttempt = 0
            hub.lastError.value = null
            if (videoDisabled) {
                videoDisabled = false
                Log.i(TAG, "Recording is stable, video will be retried on next start")
            }
        }.also { mainHandler.postDelayed(it, STABLE_AFTER_MS) }
    }

    /** Вызывается из аудиопотока в начале каждого пика. Возвращает true, если push поставлен в очередь. */
    private fun handleNoise(levelDb: Float, timeMs: Long, fileName: String?): Boolean {
        val sent = graph.notifier.onNoise(levelDb, timeMs, fileName, graph.settings.state.value, hub.localUrl.value)
        lastPeakText = "${Fmt.time(timeMs)} · ${Fmt.db(levelDb)}" + (fileName?.let { " · $it" } ?: "")
        lastPeakAt = System.currentTimeMillis()
        updateNotification()
        return sent
    }

    // ------------------------------------------------------------------ notifications

    private fun updateStorageWarning(freeBytes: Long) {
        lastStorageFreeBytes = freeBytes
        hub.storage.update { it?.copy(freeBytes = freeBytes) }
        val preferences = graph.settings
        if (freeBytes >= STORAGE_WARNING_RESET_BYTES) {
            if (preferences.lowStorageNotificationShown) {
                getSystemService(android.app.NotificationManager::class.java)?.cancel(Notifications.LOW_STORAGE_ID)
                preferences.lowStorageNotificationShown = false
            }
            if (preferences.lowStoragePushDelivered) preferences.lowStoragePushDelivered = false
            nextStoragePushAttemptAt = 0L
            return
        }
        if (freeBytes > STORAGE_WARNING_BYTES) return

        if (!preferences.lowStorageNotificationShown && Notifications.showLowStorage(this, freeBytes)) {
            preferences.lowStorageNotificationShown = true
        }
        val now = SystemClock.elapsedRealtime()
        if (preferences.lowStoragePushDelivered || storagePushInFlight || now < nextStoragePushAttemptAt) return
        storagePushInFlight = graph.notifier.onLowStorage(freeBytes, preferences.state.value, hub.localUrl.value) { delivered ->
            mainHandler.post {
                storagePushInFlight = false
                if (delivered && lastStorageFreeBytes < STORAGE_WARNING_RESET_BYTES) {
                    preferences.lowStoragePushDelivered = true
                }
            }
        }
        if (storagePushInFlight) nextStoragePushAttemptAt = now + STORAGE_PUSH_RETRY_MS
    }

    private fun updateNotification() {
        if (tier == Tier.NONE) return
        val wait = (NOTIFICATION_MIN_INTERVAL_MS - (System.currentTimeMillis() - lastNotificationAt)).coerceAtLeast(0)
        mainHandler.removeCallbacks(notificationRunnable)
        mainHandler.postDelayed(notificationRunnable, wait)
    }

    private fun buildNotification(): android.app.Notification {
        val settings = graph.settings.state.value
        val phase = hub.phase.value
        val recording = phase == ServicePhase.RECORDING || phase == ServicePhase.STARTING || phase == ServicePhase.STOPPING
        val spec = when {
            recording -> {
                val mode = when (activeKind ?: if (settings.recordMode == RecordMode.VIDEO_AUDIO) RecordingKind.VIDEO else RecordingKind.AUDIO) {
                    RecordingKind.VIDEO -> interfaceText("video + audio", "видео + звук")
                    RecordingKind.AUDIO -> interfaceText("audio only", "только звук")
                }
                val peak = lastPeakText?.takeIf { System.currentTimeMillis() - lastPeakAt < PEAK_HIGHLIGHT_MS }
                Notifications.Spec(
                    title = if (phase == ServicePhase.RECORDING) interfaceText("Recording · $mode", "Идётся запись · $mode") else interfaceText("Preparing to record…", "Запись · подготовка…"),
                    text = listOfNotNull(
                        hub.currentFile.value ?: interfaceText("${settings.segmentMinutes} min segment", "Сегмент ${settings.segmentMinutes} мин"),
                        peak?.let { interfaceText("Latest peak: $it", "Последний пик: $it") },
                    ).joinToString("\n"),
                    recording = true,
                    actions = listOf(Notifications.Action(
                        if (settings.recordingSchedule.enabled) interfaceText("Disable schedule", "Отключить расписание")
                        else interfaceText("Stop", "Стоп"), ACTION_STOP_RECORDING)),
                )
            }
            hub.retryAt.value != null -> Notifications.Spec(
                title = interfaceText("Recording failed. Retrying in ", "Ошибка записи — повтор через ") +
                    (((hub.retryAt.value ?: System.currentTimeMillis()) - System.currentTimeMillis()) / 1000).coerceAtLeast(1) + interfaceText(" s", " с"),
                text = hub.lastError.value ?: interfaceText("Camera or encoder unresponsive", "Камера или кодек не ответили"),
                recording = false,
                actions = listOf(
                    Notifications.Action(interfaceText("Stop", "Остановить"), ACTION_STOP_RECORDING),
                ),
            )
            hub.pendingAutoStart.value -> Notifications.Spec(
                title = interfaceText("Android blocked recording", "Запись заблокирована системой"),
                text = interfaceText("Open NightWatch or tap Resume recording to grant camera and microphone access.", "Android не даёт камеру и микрофон в фоне. Откройте приложение или нажмите «Продолжить запись»"),
                recording = false,
                alerting = true,
                actions = listOf(
                    Notifications.Action(interfaceText("Resume recording", "Продолжить запись"), ACTION_START_RECORDING),
                    Notifications.Action(interfaceText("Close", "Закрыть"), ACTION_STOP_SERVICE),
                ),
            )
            settings.recordingSchedule.enabled -> {
                val schedule = settings.recordingSchedule
                val ready = hub.scheduleReady.value
                val window = "${Fmt.minuteOfDay(schedule.startMinute)}–${Fmt.minuteOfDay(schedule.endMinute)}"
                Notifications.Spec(
                    title = if (ready) interfaceText("Daily recording · $window", "Запись ежедневно · $window")
                        else interfaceText("Activate the recording schedule", "Активируйте расписание записи"),
                    text = if (ready) interfaceText("Waiting for the next recording window", "Ожидание следующего окна записи")
                        else interfaceText("Open NightWatch on the recording phone to give Android access to the camera and microphone.",
                            "Откройте NightWatch на записывающем телефоне, чтобы Android разрешил доступ к камере и микрофону."),
                    recording = false,
                    alerting = !ready,
                )
            }
            else -> Notifications.Spec(
                title = interfaceText("Web archive running · recording stopped", "Веб-архив активен · запись остановлена"),
                text = hub.localUrl.value?.let { interfaceText("$it\nTap to open NightWatch", "$it\nНажмите, чтобы открыть приложение") } ?: interfaceText("Wi-Fi unavailable", "Wi-Fi-сеть недоступна"),
                recording = false,
                actions = listOf(
                    Notifications.Action(interfaceText("Start recording", "Старт записи"), ACTION_START_RECORDING),
                    Notifications.Action(interfaceText("Close", "Закрыть"), ACTION_STOP_SERVICE),
                ),
            )
        }
        return Notifications.build(this, spec)
    }

    private fun postNotification() {
        if (tier == Tier.NONE) return
        runCatching {
            getSystemService(android.app.NotificationManager::class.java)
                ?.notify(Notifications.MAIN_ID, buildNotification())
        }.onFailure { Log.w(TAG, "Notification update failed", it) }
    }

    // ------------------------------------------------------------------ status for web / UI

    private fun buildStatus(): StatusDto {
        val settings = graph.settings.state.value
        val phase = hub.phase.value
        val battery = hub.battery.value
        val ntfy = hub.ntfy.value
        val usage = hub.storage.value ?: storage.usage(settings.storageLimit)
        val lastEvent = hub.lastNoiseEvent.value
        return StatusDto(
            phase = phase.name,
            recording = phase == ServicePhase.RECORDING,
            mode = when (activeKind ?: if (settings.recordMode == RecordMode.VIDEO_AUDIO) RecordingKind.VIDEO else RecordingKind.AUDIO) {
                RecordingKind.VIDEO -> "video"
                RecordingKind.AUDIO -> "audio"
            },
            currentFile = hub.currentFile.value,
            segmentStartedAt = hub.segmentStartedAt.value,
            segmentDurationSec = hub.segmentDurationSec.value.takeIf { it > 0 } ?: settings.segmentMinutes * 60,
            blockedBySystem = hub.pendingAutoStart.value,
            schedule = scheduleStatus(),
            audioSource = hub.audioSource.value,
            videoInfo = hub.videoInfo.value,
            noiseDbFs = hub.noiseDb.value,
            noiseThresholdDbFs = settings.noiseThresholdDb,
            lastNoiseEvent = lastEvent?.let {
                NoiseEventDto(it.startedAt, it.peakAt, it.peakDb, it.durationMs, it.notified)
            },
            storage = StorageDto(
                archiveBytes = usage.archiveBytes,
                limitBytes = usage.limitBytes,
                freeBytes = usage.freeBytes,
                totalBytes = usage.totalBytes,
                lockedBytes = usage.lockedBytes,
                recordingCount = usage.recordingCount,
            ),
            battery = with(battery) { BatteryDto(level, charging, acPlugged, usbPlugged) },
            server = ServerDto(
                url = hub.localUrl.value,
                port = serverPort.takeIf { it > 0 } ?: settings.serverPort,
                authRequired = graph.auth.enabled,
                error = hub.serverError.value,
            ),
            ntfy = NtfyDto(
                enabled = settings.ntfyEnabled,
                topicConfigured = settings.ntfyTopicValid,
                priority = settings.ntfyPriority.wire,
                cooldownMinutes = settings.ntfyCooldownMinutes,
                nightOnly = settings.ntfyNightOnly,
                windowStartHour = settings.ntfyWindowStartHour,
                windowEndHour = settings.ntfyWindowEndHour,
                lastSuccessAt = ntfy.lastSuccessAt,
                lastError = ntfy.lastError,
                sending = ntfy.sending,
            ),
            device = DeviceDto(
                model = "${Build.MANUFACTURER} ${Build.MODEL}",
                androidVersion = Build.VERSION.RELEASE ?: "",
                sdkInt = Build.VERSION.SDK_INT,
            ),
            timeZoneOffsetMinutes = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000,
            lastError = hub.lastError.value,
            serverTime = System.currentTimeMillis(),
        )
    }

    companion object {
        private const val TAG = "NightWatch/Service"
        const val ACTION_START_RECORDING = "com.nightwatch.noise.action.START_RECORDING"
        const val ACTION_STOP_RECORDING = "com.nightwatch.noise.action.STOP_RECORDING"
        const val ACTION_STOP_SERVICE = "com.nightwatch.noise.action.STOP_SERVICE"
        const val ACTION_START_WEB = "com.nightwatch.noise.action.START_WEB"
        const val ACTION_APPLY_SCHEDULE = "com.nightwatch.noise.action.APPLY_SCHEDULE"
        const val ACTION_SETTINGS_CHANGED = "com.nightwatch.noise.action.SETTINGS_CHANGED"
        const val EXTRA_RESTART_ENGINE = "restart_engine"
        /** Источник команды «записывать» — имя [StartTrigger]; от него зависит право службы на камеру и микрофон. */
        const val EXTRA_TRIGGER = "trigger"
        /** Только для debug-сборки: длина сегмента в секундах (проверка ротации на эмуляторе). */
        const val EXTRA_DEBUG_SEGMENT_SECONDS = "debug_segment_seconds"
        /** Только для debug-сборки: порог шума в dBFS (на эмуляторе без микрофона — тишина около −80 dBFS). */
        const val EXTRA_DEBUG_NOISE_THRESHOLD_DB = "debug_noise_threshold_db"
        private const val NOTIFICATION_MIN_INTERVAL_MS = 2_000L
        private const val STORAGE_CHECK_INTERVAL_MS = 30_000L
        private const val STORAGE_WARNING_BYTES = 2L * 1024 * 1024 * 1024
        private const val STORAGE_WARNING_RESET_BYTES = STORAGE_WARNING_BYTES + 256L * 1024 * 1024
        private const val STORAGE_PUSH_RETRY_MS = 5 * 60_000L
        private const val MAIN_SYNC_TIMEOUT_MS = 3_000L
        private val BLOCKED_MESSAGE get() =
            interfaceText("Open NightWatch or tap Resume recording in the notification to grant access.", "Android не даёт камеру и микрофон в фоне — откройте приложение или нажмите «Продолжить запись» в уведомлении")
        private const val PEAK_HIGHLIGHT_MS = 60_000L
        private const val RESTART_BASE_MS = 5_000L
        private const val RESTART_MAX_MS = 120_000L
        private const val FAILURES_BEFORE_AUDIO_ONLY = 3
        private const val STABLE_AFTER_MS = 60_000L
    }
}
