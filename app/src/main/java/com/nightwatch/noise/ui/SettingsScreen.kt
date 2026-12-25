package com.nightwatch.noise.ui

import com.nightwatch.noise.util.interfaceText
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nightwatch.noise.core.CameraFacing
import com.nightwatch.noise.core.NtfyPriority
import com.nightwatch.noise.core.RecordMode
import com.nightwatch.noise.core.ServicePhase
import com.nightwatch.noise.core.StorageLimit
import com.nightwatch.noise.ntfy.NtfyNotifier
import com.nightwatch.noise.recorder.NoiseDetector
import com.nightwatch.noise.ui.theme.Accent
import com.nightwatch.noise.ui.theme.Alert
import com.nightwatch.noise.ui.theme.Ok
import com.nightwatch.noise.util.Fmt

/** Экран настроек: запись, детектор шума, веб-сервер, ntfy, фоновая работа. */
@Composable
fun SettingsScreen(vm: MainViewModel, onBack: () -> Unit) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val noiseDb by vm.noiseDb.collectAsStateWithLifecycle()
    val ntfy by vm.ntfy.collectAsStateWithLifecycle()
    val storage by vm.storage.collectAsStateWithLifecycle()
    val url by vm.localUrl.collectAsStateWithLifecycle()
    val batteryOptimized by vm.batteryOptimized.collectAsStateWithLifecycle()
    val phase by vm.phase.collectAsStateWithLifecycle()
    val activity = LocalContext.current.findActivity()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .systemBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = interfaceText("Back", "Назад"), tint = MaterialTheme.colorScheme.onSurface)
            }
            Text(interfaceText("Settings", "Настройки"), style = MaterialTheme.typography.titleLarge)
        }

        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Section(interfaceText("Recording", "Запись")) {
                ChoiceRow(
                    title = interfaceText("Mode", "Режим"),
                    options = RecordMode.entries.map { it to it.title },
                    selected = settings.recordMode,
                ) { mode -> vm.update { it.copy(recordMode = mode) } }
                if (settings.recordMode == RecordMode.VIDEO_AUDIO) {
                    ChoiceRow(
                        title = interfaceText("Camera", "Камера"),
                        options = CameraFacing.entries.map { it to it.title },
                        selected = settings.cameraFacing,
                    ) { facing -> vm.update { it.copy(cameraFacing = facing) } }
                    ChoiceRow(
                        title = interfaceText("Video rotation (clockwise)", "Поворот видео (по часовой стрелке)"),
                        options = listOf(null to interfaceText("Auto", "Авто"), 0 to "0°", 90 to "90°", 180 to "180°", 270 to "270°"),
                        selected = settings.videoRotation,
                    ) { degrees -> vm.update { it.copy(videoRotation = degrees) } }
                }
                ChoiceRow(
                    title = interfaceText("Segment duration", "Длительность сегмента"),
                    options = listOf(10 to interfaceText("10 min", "10 мин"), 15 to interfaceText("15 min", "15 мин")),
                    selected = settings.segmentMinutes,
                ) { minutes -> vm.update { it.copy(segmentMinutes = minutes) } }
                ChoiceRow(
                    title = interfaceText("Archive limit", "Лимит архива"),
                    options = StorageLimit.entries.map { it to it.title },
                    selected = settings.storageLimit,
                ) { limit -> vm.update { it.copy(storageLimit = limit) } }
                ChoiceRow(
                    title = interfaceText("Automatic cleanup", "Автоочистка по возрасту записей"),
                    options = listOf(
                        0 to interfaceText("Off", "Выкл."),
                        1 to interfaceText("Daily", "Ежедневно"),
                        3 to interfaceText("Every 3 days", "Раз в 3 дня"),
                        7 to interfaceText("Weekly", "Раз в неделю"),
                    ),
                    selected = settings.cleanupIntervalDays,
                ) { days -> vm.update { it.copy(cleanupIntervalDays = days) } }
                if (settings.cleanupIntervalDays > 0) {
                    ChoiceRow(
                        title = interfaceText("Delete recordings older than (days)", "Удалять записи старше (дней)"),
                        options = listOf(1, 3, 7, 14, 30, 60, 90).map { it to it.toString() },
                        selected = settings.retentionDays,
                    ) { days -> vm.update { it.copy(retentionDays = days) } }
                    SmallText(interfaceText(
                        "Age is measured from the end of recording. Starred and active recordings are kept. Android may delay cleanup.",
                        "Срок отсчитывается с конца записи. Записи со звездой и текущая запись сохраняются. Android может отложить проверку.",
                    ))
                }
                storage?.let {
                    SmallText(
                        interfaceText("${Fmt.bytes(it.archiveBytes)} of ${Fmt.bytes(it.limitBytes)} used, ", "Занято ${Fmt.bytes(it.archiveBytes)} из ${Fmt.bytes(it.limitBytes)}, ") +
                            interfaceText("${Fmt.bytes(it.lockedBytes)} protected. NightWatch automatically removes the oldest unprotected recordings. ", "защищено ${Fmt.bytes(it.lockedBytes)}. Самые старые незащищённые записи ") +
                            interfaceText("Starred recordings (★) are kept.", "удаляются автоматически; защищённые (★) не трогаются."),
                    )
                }
                SmallText(interfaceText("NightWatch alerts you when free space reaches 2 GB or less.", "NightWatch предупредит, когда свободного места останется 2 ГБ или меньше."))
            }

            Section(com.nightwatch.noise.util.interfaceText("Recording schedule", "Расписание записи")) {
                RecordingScheduleSettings(vm, settings.recordingSchedule)
            }

            Section(interfaceText("Noise detection", "Детектор шума")) {
                Text(
                    interfaceText("Detection threshold: ${Fmt.db(settings.noiseThresholdDb.toFloat())}", "Порог срабатывания: ${Fmt.db(settings.noiseThresholdDb.toFloat())}"),
                    style = MaterialTheme.typography.titleSmall,
                )
                Slider(
                    value = settings.noiseThresholdDb.toFloat(),
                    onValueChange = { value ->
                        val rounded = Math.round(value)
                        if (rounded != settings.noiseThresholdDb) vm.update { it.copy(noiseThresholdDb = rounded) }
                    },
                    valueRange = NoiseDetector.THRESHOLD_MIN.toFloat()..NoiseDetector.THRESHOLD_MAX.toFloat(),
                    steps = NoiseDetector.THRESHOLD_MAX - NoiseDetector.THRESHOLD_MIN - 1,
                )
                NoiseMeter(levelDb = noiseDb, thresholdDb = settings.noiseThresholdDb)
                SmallText(
                    interfaceText("The microphone currently reads ${Fmt.db(noiseDb)}. Peaks above the threshold are logged. ", "Сейчас микрофон показывает ${Fmt.db(noiseDb)}. Все пики выше порога попадают в журнал ") +
                        interfaceText("Push notifications follow the configured interval.", "записи; push при этом отправляется не чаще заданного интервала."),
                )
            }

            Section(interfaceText("Web server", "Веб-сервер")) {
                SwitchRow(interfaceText("Web archive on your network", "Веб-архив в локальной сети"), settings.serverEnabled) { enabled ->
                    vm.update { it.copy(serverEnabled = enabled) }
                }
                PortRow(port = settings.serverPort, onChange = { port -> vm.update { it.copy(serverPort = port) } })
                OutlinedTextField(
                    value = settings.serverPin,
                    onValueChange = { pin -> vm.update { it.copy(serverPin = pin.filter(Char::isDigit).take(12)) } },
                    label = { Text(interfaceText("Archive PIN (leave blank for open access)", "PIN для входа в архив (пусто — без защиты)")) },
                    supportingText = { Text(interfaceText("Basic Auth also works with any username and the PIN as the password", "Подходит и Basic Auth: любое имя пользователя, PIN — пароль")) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                SmallText(
                    if (url != null) interfaceText("Archive address: $url", "Адрес архива: $url") else interfaceText("Wi-Fi is disconnected. The archive is available on this device.", "Wi-Fi не подключён — архив пока доступен только на этом устройстве"),
                )
            }

            Section(interfaceText("ntfy notifications", "Уведомления ntfy")) {
                SwitchRow(interfaceText("Send push notifications to ntfy", "Отправлять push в ntfy"), settings.ntfyEnabled) { enabled ->
                    vm.update { it.copy(ntfyEnabled = enabled) }
                }
                OutlinedTextField(
                    value = settings.ntfyServerUrl,
                    onValueChange = { urlText -> vm.update { it.copy(ntfyServerUrl = urlText.take(200)) } },
                    label = { Text(interfaceText("ntfy server address", "Адрес сервера ntfy")) },
                    supportingText = { Text(interfaceText("Enter the server, such as https://ntfy.sh, and set the topic below.", "Например, https://ntfy.sh. Имя топика укажите ниже.")) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = settings.ntfyTopic,
                    onValueChange = { topic ->
                        vm.update {
                            it.copy(ntfyTopic = topic.filter { ch -> ch.isLetterOrDigit() || ch == '-' || ch == '_' }.take(64))
                        }
                    },
                    label = { Text(interfaceText("Topic name", "Имя топика")) },
                    supportingText = {
                        Text(
                            when {
                                settings.ntfyTopic.isBlank() -> interfaceText("Example: nightwatch-7f3a9c", "Например: nightwatch-7f3a9c")
                                settings.ntfyTopicValid -> interfaceText("Valid topic name", "Латиница, цифры, «-» и «_» — корректно")
                                else -> interfaceText("Use up to 64 letters, digits, hyphens or underscores", "Допустимы латиница, цифры, «-» и «_», до 64 символов")
                            },
                        )
                    },
                    isError = settings.ntfyTopic.isNotBlank() && !settings.ntfyTopicValid,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(onClick = { vm.update { it.copy(ntfyTopic = NtfyNotifier.generateTopic()) } }) {
                    Text(interfaceText("Generate a random topic name", "Сгенерировать случайное сложное имя"))
                }
                SmallText(interfaceText("Use a random name for a public topic. Manage protected-topic access in your ntfy account.", "Для открытого топика выберите случайное имя. У закрытого топика доступ задаётся в аккаунте ntfy."))
                OutlinedTextField(
                    value = settings.ntfyToken,
                    onValueChange = { token -> vm.update { it.copy(ntfyToken = token.take(400)) } },
                    label = { Text(interfaceText("ntfy access token", "Токен доступа ntfy")) },
                    supportingText = { Text(interfaceText("Use a token from Account on the same server. Leave blank for a public topic.", "Возьмите токен в разделе Account на том же сервере. Для открытого топика поле можно оставить пустым.")) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                ChoiceRow(
                    title = interfaceText("Priority", "Приоритет"),
                    options = NtfyPriority.entries.map { it to it.title },
                    selected = settings.ntfyPriority,
                ) { priority -> vm.update { it.copy(ntfyPriority = priority) } }
                ChoiceRow(
                    title = interfaceText("Minimum interval between noise alerts", "Антиспам: не чаще одного push в"),
                    options = listOf(1 to interfaceText("1 min", "1 мин"), 3 to interfaceText("3 min", "3 мин"), 5 to interfaceText("5 min", "5 мин"), 10 to interfaceText("10 min", "10 мин"), 15 to interfaceText("15 min", "15 мин")),
                    selected = settings.ntfyCooldownMinutes,
                ) { minutes -> vm.update { it.copy(ntfyCooldownMinutes = minutes) } }
                SwitchRow(interfaceText("Send noise alerts only during selected hours", "Отправлять пики только в выбранные часы"), settings.ntfyNightOnly) { nightOnly ->
                    vm.update { it.copy(ntfyNightOnly = nightOnly) }
                }
                SmallText(interfaceText("Storage alerts are sent at any time. These settings apply to noise alerts.", "Расписание и антиспам относятся к пикам шума. Оповещения о свободном месте отправляются в любое время."))
                if (settings.ntfyNightOnly) {
                    HourSlider(label = interfaceText("From", "С"), hour = settings.ntfyWindowStartHour) { hour ->
                        vm.update { it.copy(ntfyWindowStartHour = hour) }
                    }
                    HourSlider(label = interfaceText("Until", "До"), hour = settings.ntfyWindowEndHour) { hour ->
                        vm.update { it.copy(ntfyWindowEndHour = hour) }
                    }
                }
                Button(onClick = { vm.sendTestNotification() }, modifier = Modifier.fillMaxWidth()) {
                    Text(interfaceText("Send test notification", "Отправить тестовое уведомление"))
                }
                val ntfyState = ntfy
                val status = when {
                    ntfyState.sending -> interfaceText("Sending…", "Отправка…")
                    ntfyState.lastError != null -> interfaceText("Error: ${ntfyState.lastError}", "Ошибка: ${ntfyState.lastError}")
                    ntfyState.lastSuccessAt != null -> interfaceText("Delivered at ${Fmt.time(ntfyState.lastSuccessAt)}", "Доставлено в ${Fmt.time(ntfyState.lastSuccessAt)}")
                    else -> null
                }
                status?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (ntfyState.lastError != null && !ntfyState.sending) Alert else Ok,
                    )
                }
            }

            Section(interfaceText("Background activity", "Фоновая работа")) {
                SwitchRow(interfaceText("Resume after restarting the phone", "Запускать запись после перезагрузки"), settings.autoStartOnBoot) { autoStart ->
                    vm.update { it.copy(autoStartOnBoot = autoStart) }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(interfaceText("Battery optimization", "Оптимизация батареи"), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            if (batteryOptimized) interfaceText("Unrestricted battery use is on", "Приложение исключено — запись не усыпляется") else interfaceText("Android may suspend recording", "Не исключено — Android может усыпить запись"),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (batteryOptimized) Ok else Alert,
                        )
                    }
                    if (!batteryOptimized) {
                        TextButton(onClick = { activity?.let(vm::requestIgnoreBatteryOptimizations) }) {
                            Text(interfaceText("Allow", "Разрешить"))
                        }
                    }
                }
                SmallText(
                    interfaceText("On Xiaomi, Huawei and Honor, enable Autostart and keep NightWatch in recent apps. ", "На Xiaomi/Huawei/Honor дополнительно включите «Автозапуск» и закрепите приложение ") +
                        interfaceText("These devices manage background services differently.", "в недавних задачах — их оболочки убивают фоновые службы иначе, чем «чистый» Android."),
                )
                if (phase != ServicePhase.STOPPED) {
                    OutlinedButton(onClick = { vm.stopService() }, modifier = Modifier.fillMaxWidth()) {
                        Text(interfaceText("Stop service and web server", "Остановить службу и веб-сервер"))
                    }
                }
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = Accent)
        content()
    }
}

@Composable
private fun <T> ChoiceRow(title: String, options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for ((value, label) in options) {
                FilterChip(
                    selected = value == selected,
                    onClick = { onSelect(value) },
                    label = { Text(label) },
                )
            }
        }
    }
}

@Composable
internal fun SwitchRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun PortRow(port: Int, onChange: (Int) -> Unit) {
    var text by remember(port) { mutableStateOf(port.toString()) }
    val parsed = text.toIntOrNull()
    OutlinedTextField(
        value = text,
        onValueChange = { value ->
            text = value.filter(Char::isDigit).take(5)
            val newPort = text.toIntOrNull()
            if (newPort != null && newPort in 1024..65535 && newPort != port) onChange(newPort)
        },
        label = { Text(interfaceText("Port", "Порт")) },
        supportingText = { Text(interfaceText("Default port: 8080. Changes apply immediately.", "По умолчанию 8080. Изменение применяется сразу")) },
        isError = parsed == null || parsed !in 1024..65535,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun HourSlider(label: String, hour: Int, onChange: (Int) -> Unit) {
    Column {
        Row(Modifier.fillMaxWidth()) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            Text(String.format("%02d:00", hour), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleSmall)
        }
        Slider(
            value = hour.toFloat(),
            onValueChange = { value ->
                val rounded = Math.round(value)
                if (rounded != hour) onChange(rounded)
            },
            valueRange = 0f..23f,
            steps = 22,
        )
    }
}

@Composable
internal fun SmallText(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
