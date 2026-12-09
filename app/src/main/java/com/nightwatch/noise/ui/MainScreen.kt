package com.nightwatch.noise.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nightwatch.noise.core.BatteryState
import com.nightwatch.noise.core.NtfyState
import com.nightwatch.noise.core.RecordMode
import com.nightwatch.noise.core.ServicePhase
import com.nightwatch.noise.core.StorageUsage
import com.nightwatch.noise.ui.theme.Accent
import com.nightwatch.noise.ui.theme.Alert
import com.nightwatch.noise.ui.theme.Ok
import com.nightwatch.noise.ui.theme.RecordingDot
import com.nightwatch.noise.util.Fmt
import com.nightwatch.noise.util.interfaceText
import kotlinx.coroutines.delay

/** Главный экран: статус записи, адрес веб-архива с QR-кодом, уровень шума, питание. */
@Composable
fun MainScreen(vm: MainViewModel, onOpenSettings: () -> Unit, onBlackScreen: () -> Unit) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val phase by vm.phase.collectAsStateWithLifecycle()
    val scheduleReady by vm.scheduleReady.collectAsStateWithLifecycle()
    val currentFile by vm.currentFile.collectAsStateWithLifecycle()
    val segmentStartedAt by vm.segmentStartedAt.collectAsStateWithLifecycle()
    val segmentDurationSec by vm.segmentDurationSec.collectAsStateWithLifecycle()
    val noiseDb by vm.noiseDb.collectAsStateWithLifecycle()
    val lastEvent by vm.lastNoiseEvent.collectAsStateWithLifecycle()
    val ntfy by vm.ntfy.collectAsStateWithLifecycle()
    val url by vm.localUrl.collectAsStateWithLifecycle()
    val battery by vm.battery.collectAsStateWithLifecycle()
    val storage by vm.storage.collectAsStateWithLifecycle()
    val lastError by vm.lastError.collectAsStateWithLifecycle()
    val serverError by vm.serverError.collectAsStateWithLifecycle()
    val pending by vm.pendingAutoStart.collectAsStateWithLifecycle()
    val retryAt by vm.retryAt.collectAsStateWithLifecycle()
    val batteryOptimized by vm.batteryOptimized.collectAsStateWithLifecycle()
    val audioSource by vm.audioSource.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val activity = context.findActivity()

    val recording = phase == ServicePhase.RECORDING
    val busy = phase == ServicePhase.STARTING || phase == ServicePhase.STOPPING
    val canPreview = settings.recordMode == RecordMode.VIDEO_AUDIO && !busy && !recording && !pending && retryAt == null
    var showPreview by remember { mutableStateOf(false) }
    var previewDenied by remember { mutableStateOf(false) }
    val previewPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        showPreview = granted
        previewDenied = !granted
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { showPreview = false }
    LaunchedEffect(canPreview) { if (!canPreview) showPreview = false }
    if (showPreview && canPreview) CameraFramingDialog(settings) { showPreview = false }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("NightWatch", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(
                    interfaceText("Overnight noise recorder", "Круглосуточный регистратор шума"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onBlackScreen) {
                Box(
                    Modifier
                        .size(22.dp)
                        .border(1.dp, MaterialTheme.colorScheme.onSurfaceVariant, RoundedCornerShape(6.dp))
                        .background(Color.Black, RoundedCornerShape(6.dp)),
                )
            }
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Default.Settings, contentDescription = interfaceText("Settings", "Настройки"), tint = MaterialTheme.colorScheme.onSurface)
            }
        }

        StatusCard(
            phase = phase,
            currentFile = currentFile,
            segmentStartedAt = segmentStartedAt,
            segmentMinutes = settings.segmentMinutes,
            segmentDurationSec = segmentDurationSec,
            retryAt = retryAt,
        )

        if (settings.recordingSchedule.enabled) {
            val schedule = settings.recordingSchedule
            val window = "${Fmt.minuteOfDay(schedule.startMinute)}–${Fmt.minuteOfDay(schedule.endMinute)}"
            Text(interfaceText("Daily recording · $window", "Запись ежедневно · $window"))
            OutlinedButton(
                onClick = if (scheduleReady) onOpenSettings else vm::requestRecordingStart,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (scheduleReady) interfaceText("Edit schedule", "Настроить расписание")
                    else interfaceText("Activate schedule", "Активировать расписание"))
            }
        } else Button(
            onClick = { vm.toggleRecording() },
            enabled = !busy,
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
            colors = if (recording) {
                ButtonDefaults.buttonColors(containerColor = Color(0xFF3B1010), contentColor = Alert)
            } else {
                ButtonDefaults.buttonColors()
            },
        ) {
            when {
                busy -> CircularProgressIndicator(
                    modifier = Modifier.size(22.dp),
                    strokeWidth = 2.dp,
                    color = LocalContentColor.current,
                )

                recording -> Box(
                    Modifier
                        .size(18.dp)
                        .background(Alert, RoundedCornerShape(3.dp)),
                )

                else -> Text("▶", color = MaterialTheme.colorScheme.onPrimary)
            }
            Spacer(Modifier.width(10.dp))
            Text(
                when {
                    phase == ServicePhase.RECORDING -> interfaceText("Stop recording", "Остановить запись")
                    phase == ServicePhase.STOPPING -> interfaceText("Stopping…", "Остановка…")
                    phase == ServicePhase.STARTING -> interfaceText("Starting…", "Запуск…")
                    else -> interfaceText("Start recording", "Начать запись")
                },
                fontWeight = FontWeight.SemiBold,
            )
        }
        if (canPreview) {
            OutlinedButton(
                onClick = {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        previewDenied = false
                        showPreview = true
                    } else {
                        previewPermission.launch(Manifest.permission.CAMERA)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(interfaceText("Camera preview", "Превью камеры")) }
            if (previewDenied) Text(interfaceText("Allow NightWatch to use the camera in Android settings.", "Разрешите NightWatch доступ к камере в настройках Android."))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onBlackScreen, modifier = Modifier.weight(1f)) {
                Text(interfaceText("Black screen", "Чёрный экран"))
            }
            if (phase == ServicePhase.WEB_ONLY && retryAt == null && !settings.recordingSchedule.enabled) {
                OutlinedButton(onClick = { vm.stopService() }, modifier = Modifier.weight(1f)) {
                    Text(interfaceText("Stop service", "Остановить службу"))
                }
            }
        }
        if (pending) {
            Text(
                interfaceText("Android has restricted camera and microphone access after a restart or update. ", "Android не даёт камеру и микрофон службе, запущенной из фона (после перезагрузки или обновления). ") +
                    interfaceText("You can resume recording from this screen.", "Приложение открыто — запись можно продолжить."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = { vm.requestRecordingStart() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text(interfaceText("Grant camera and microphone access", "Продолжить запись — разрешить камеру и микрофон"))
            }
        }

        lastError?.let { Notice(it) }
        serverError?.let { Notice(it) }

        UrlCard(url = url, onCopy = { url?.let { clipboard.setText(AnnotatedString(it)) } })

        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        interfaceText("Noise level", "Уровень шума"),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.weight(1f))
                    val loud = (noiseDb ?: -99f) >= settings.noiseThresholdDb
                    Text(
                        Fmt.db(noiseDb),
                        style = MaterialTheme.typography.headlineSmall,
                        fontFamily = FontFamily.Monospace,
                        color = if (loud) Alert else MaterialTheme.colorScheme.onSurface,
                    )
                }
                NoiseMeter(levelDb = noiseDb, thresholdDb = settings.noiseThresholdDb)
                Text(
                    interfaceText("Threshold: ${Fmt.db(settings.noiseThresholdDb.toFloat())} · source: ${audioSource ?: "—"}", "Порог: ${Fmt.db(settings.noiseThresholdDb.toFloat())} · источник: ${audioSource ?: "—"}"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val event = lastEvent
                if (event != null) {
                    val pushed = if (event.notified) interfaceText(" · notification sent", " · push отправлен") else ""
                    Text(
                        interfaceText("Latest peak: ${Fmt.time(event.peakAt)} · ${Fmt.db(event.peakDb)}$pushed", "Последний пик: ${Fmt.time(event.peakAt)} · ${Fmt.db(event.peakDb)}$pushed"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        InfoRow("ntfy", ntfyStatus(ntfy, settings.ntfyEnabled))
        InfoRow(interfaceText("Power", "Питание"), powerStatus(battery))
        InfoRow(interfaceText("Storage", "Хранилище"), storageText(storage, settings.storageLimit.title))

        if (!batteryOptimized) {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1C1500)),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(interfaceText("Background activity is restricted", "Фоновая работа ограничена"), style = MaterialTheme.typography.titleSmall, color = Accent)
                    Text(
                        interfaceText("Battery optimization can interrupt recording and the web archive when the screen is off. ", "Оптимизация батареи может усыпить запись и оборвать веб-архив, когда экран погашен. ") +
                            interfaceText("Allow unrestricted background activity for continuous recording.", "Разрешите приложению работать без ограничений — это критично для круглосуточной записи."),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = { activity?.let(vm::requestIgnoreBatteryOptimizations) }) {
                        Text(interfaceText("Allow unrestricted battery use", "Исключить из оптимизации батареи"))
                    }
                }
            }
        }

        Text(
            interfaceText("Recordings: ${vm.recordingsDirectory.absolutePath}", "Записи: ${vm.recordingsDirectory.absolutePath}"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
    }
}

/** Секундный тик для прогресса сегмента. */
@Composable
private fun rememberClock(): Long {
    val tick by produceState(initialValue = System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1000)
        }
    }
    return tick
}

@Composable
private fun StatusCard(
    phase: ServicePhase,
    currentFile: String?,
    segmentStartedAt: Long?,
    segmentMinutes: Int,
    segmentDurationSec: Int,
    retryAt: Long?,
) {
    val now = rememberClock()
    // Пока движок не отчитался о длине сегмента (запись не идёт), берём её из настроек
    val segmentMs = (if (segmentDurationSec > 0) segmentDurationSec else segmentMinutes * 60) * 1000f
    val recording = phase == ServicePhase.RECORDING
    val title = when (phase) {
        ServicePhase.STOPPED -> interfaceText("Recording stopped", "Запись остановлена")
        ServicePhase.WEB_ONLY -> if (retryAt != null) interfaceText("Restarting recording…", "Перезапуск записи…") else interfaceText("Recording stopped", "Запись остановлена")
        ServicePhase.STARTING -> interfaceText("Starting recording…", "Запуск записи…")
        ServicePhase.RECORDING -> interfaceText("Recording", "Идёт запись")
        ServicePhase.STOPPING -> interfaceText("Stopping recording…", "Остановка записи…")
    }
    val transition = rememberInfiniteTransition(label = "recBlink")
    val blink by transition.animateFloat(
        initialValue = 1f,
        targetValue = if (recording) 0.25f else 1f,
        animationSpec = infiniteRepeatable(animation = tween(700), repeatMode = RepeatMode.Reverse),
        label = "recBlinkAlpha",
    )
    val dotColor = when {
        recording -> RecordingDot
        phase == ServicePhase.STARTING || phase == ServicePhase.STOPPING || retryAt != null -> Accent
        else -> Color(0xFF616161)
    }
    val progress = if (recording && segmentStartedAt != null) {
        ((now - segmentStartedAt).toFloat() / segmentMs).coerceIn(0f, 1f)
    } else {
        0f
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(12.dp)
                        .alpha(blink)
                        .clip(RoundedCornerShape(50))
                        .background(dotColor),
                )
                Spacer(Modifier.width(10.dp))
                Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            }
            if (recording) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp),
                    color = Accent,
                    trackColor = Color(0xFF1E1E1E),
                    strokeCap = StrokeCap.Round,
                )
            }
            Text(
                currentFile ?: interfaceText("$segmentMinutes min per segment", "Сегмент по $segmentMinutes мин"),
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (recording && segmentStartedAt != null) {
                Text(
                    interfaceText("Current segment: ${Fmt.duration(now - segmentStartedAt)}", "В текущем сегменте: ${Fmt.duration(now - segmentStartedAt)}"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (retryAt != null) {
                Text(
                    interfaceText("Retrying in ${((retryAt - now) / 1000).coerceAtLeast(1)} s", "Повторная попытка через ${((retryAt - now) / 1000).coerceAtLeast(1)} с"),
                    style = MaterialTheme.typography.bodySmall,
                    color = Accent,
                )
            }
        }
    }
}

@Composable
private fun UrlCard(url: String?, onCopy: () -> Unit) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                interfaceText("Web archive on your network", "Веб-архив в локальной сети"),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SelectionContainer {
                Text(
                    url ?: interfaceText("Wi-Fi disconnected", "Wi-Fi не подключён"),
                    style = MaterialTheme.typography.headlineSmall,
                    fontFamily = FontFamily.Monospace,
                    color = if (url != null) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    textAlign = TextAlign.Center,
                )
            }
            if (url != null) {
                QrCodeImage(content = url, size = 176.dp)
                Text(
                    interfaceText("Scan with another phone or open on a computer on the same Wi-Fi network", "Отсканируйте с другого телефона или откройте на компьютере в той же Wi-Fi-сети"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                TextButton(onClick = onCopy) { Text(interfaceText("Copy address", "Скопировать адрес")) }
            }
        }
    }
}

@Composable
private fun Notice(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = Alert,
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, Color(0xFF4A1C1C), RoundedCornerShape(10.dp))
            .padding(12.dp),
    )
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(96.dp),
        )
        Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

/** Полоса уровня от −70 до 0 dBFS с белой меткой порога срабатывания. */
@Composable
fun NoiseMeter(levelDb: Float?, thresholdDb: Int, modifier: Modifier = Modifier) {
    val animated by animateFloatAsState(
        targetValue = meterFraction(levelDb),
        animationSpec = tween(80),
        label = "noiseLevel",
    )
    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .height(14.dp),
    ) {
        val width = maxWidth
        val thresholdFraction = ((thresholdDb - METER_MIN_DB) / (METER_MAX_DB - METER_MIN_DB)).coerceIn(0f, 1f)
        Box(
            Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(7.dp))
                .background(Color(0xFF1E1E1E)),
        )
        if (animated > 0.005f) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .width(width * animated)
                    .clip(RoundedCornerShape(7.dp))
                    .background(if ((levelDb ?: -99f) >= thresholdDb) Alert else Ok),
            )
        }
        Box(
            Modifier
                .offset(x = width * thresholdFraction - 1.dp)
                .width(2.dp)
                .fillMaxHeight()
                .background(Color.White),
        )
    }
}

// Шкала та же, что в веб-архиве; −90 — «пол» детектора, ниже которого уровень не различим
private const val METER_MIN_DB = -90f
private const val METER_MAX_DB = 0f

private fun meterFraction(levelDb: Float?): Float =
    (((levelDb ?: METER_MIN_DB) - METER_MIN_DB) / (METER_MAX_DB - METER_MIN_DB)).coerceIn(0f, 1f)

internal fun powerStatus(b: BatteryState): String {
    val level = if (b.level >= 0) "${b.level}%" else "—"
    val source = when {
        b.acPlugged -> interfaceText("charging · AC power", "заряжается · от сети")
        b.usbPlugged -> interfaceText("charging · USB", "заряжается · USB")
        b.charging -> interfaceText("charging", "заряжается")
        else -> interfaceText("on battery", "от батареи")
    }
    return "$level · $source"
}

internal fun ntfyStatus(state: NtfyState, enabled: Boolean): String = when {
    !enabled -> interfaceText("off", "выключен")
    state.lastError != null -> interfaceText("on · error: ${state.lastError}", "активен · ошибка: ${state.lastError}")
    state.lastSuccessAt != null -> interfaceText("on · last push at ${Fmt.time(state.lastSuccessAt)}", "активен · последний push в ${Fmt.time(state.lastSuccessAt)}")
    state.sending -> interfaceText("on · sending…", "активен · отправка…")
    else -> interfaceText("on · no push sent yet", "активен · push ещё не отправлялся")
}

private fun storageText(usage: StorageUsage?, limitTitle: String): String {
    if (usage == null) return "—"
    return interfaceText("Archive ${Fmt.bytes(usage.archiveBytes)} of ${Fmt.bytes(usage.limitBytes)} ($limitTitle) · ", "Архив ${Fmt.bytes(usage.archiveBytes)} из ${Fmt.bytes(usage.limitBytes)} ($limitTitle) · ") +
        interfaceText("${Fmt.bytes(usage.freeBytes)} free · recordings: ${usage.recordingCount}", "свободно ${Fmt.bytes(usage.freeBytes)} · записей: ${usage.recordingCount}")
}
