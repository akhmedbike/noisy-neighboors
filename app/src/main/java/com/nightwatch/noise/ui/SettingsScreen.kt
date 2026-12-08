package com.nightwatch.noise.ui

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
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад", tint = MaterialTheme.colorScheme.onSurface)
            }
            Text("Настройки", style = MaterialTheme.typography.titleLarge)
        }

        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Section("Запись") {
                ChoiceRow(
                    title = "Режим",
                    options = RecordMode.entries.map { it to it.title },
                    selected = settings.recordMode,
                ) { mode -> vm.update { it.copy(recordMode = mode) } }
                if (settings.recordMode == RecordMode.VIDEO_AUDIO) {
                    ChoiceRow(
                        title = "Камера",
                        options = CameraFacing.entries.map { it to it.title },
                        selected = settings.cameraFacing,
                    ) { facing -> vm.update { it.copy(cameraFacing = facing) } }
                    ChoiceRow(
                        title = "Поворот видео (по часовой стрелке)",
                        options = listOf(null to "Авто", 0 to "0°", 90 to "90°", 180 to "180°", 270 to "270°"),
                        selected = settings.videoRotation,
                    ) { degrees -> vm.update { it.copy(videoRotation = degrees) } }
                }
                ChoiceRow(
                    title = "Длительность сегмента",
                    options = listOf(10 to "10 мин", 15 to "15 мин"),
                    selected = settings.segmentMinutes,
                ) { minutes -> vm.update { it.copy(segmentMinutes = minutes) } }
                ChoiceRow(
                    title = "Лимит архива",
                    options = StorageLimit.entries.map { it to it.title },
                    selected = settings.storageLimit,
                ) { limit -> vm.update { it.copy(storageLimit = limit) } }
                storage?.let {
                    SmallText(
                        "Занято ${Fmt.bytes(it.archiveBytes)} из ${Fmt.bytes(it.limitBytes)}, " +
                            "защищено ${Fmt.bytes(it.lockedBytes)}. Самые старые незащищённые записи " +
                            "удаляются автоматически; защищённые (★) не трогаются.",
                    )
                }
                SmallText("NightWatch предупредит, когда свободного места останется 2 ГБ или меньше.")
            }

            Section("Детектор шума") {
                Text(
                    "Порог срабатывания: ${Fmt.db(settings.noiseThresholdDb.toFloat())}",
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
                    "Сейчас микрофон показывает ${Fmt.db(noiseDb)}. Все пики выше порога попадают в журнал " +
                        "записи; push при этом отправляется не чаще заданного интервала.",
                )
            }

            Section("Веб-сервер") {
                SwitchRow("Веб-архив в локальной сети", settings.serverEnabled) { enabled ->
                    vm.update { it.copy(serverEnabled = enabled) }
                }
                PortRow(port = settings.serverPort, onChange = { port -> vm.update { it.copy(serverPort = port) } })
                OutlinedTextField(
                    value = settings.serverPin,
                    onValueChange = { pin -> vm.update { it.copy(serverPin = pin.filter(Char::isDigit).take(12)) } },
                    label = { Text("PIN для входа в архив (пусто — без защиты)") },
                    supportingText = { Text("Подходит и Basic Auth: любое имя пользователя, PIN — пароль") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                SmallText(
                    if (url != null) "Адрес архива: $url" else "Wi-Fi не подключён — архив пока доступен только на этом устройстве",
                )
            }

            Section("Уведомления ntfy") {
                SwitchRow("Отправлять push в ntfy", settings.ntfyEnabled) { enabled ->
                    vm.update { it.copy(ntfyEnabled = enabled) }
                }
                OutlinedTextField(
                    value = settings.ntfyServerUrl,
                    onValueChange = { urlText -> vm.update { it.copy(ntfyServerUrl = urlText.take(200)) } },
                    label = { Text("Адрес сервера ntfy") },
                    supportingText = { Text("Например, https://ntfy.sh. Имя топика укажите ниже.") },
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
                    label = { Text("Имя топика") },
                    supportingText = {
                        Text(
                            when {
                                settings.ntfyTopic.isBlank() -> "Например: nightwatch-7f3a9c"
                                settings.ntfyTopicValid -> "Латиница, цифры, «-» и «_» — корректно"
                                else -> "Допустимы латиница, цифры, «-» и «_», до 64 символов"
                            },
                        )
                    },
                    isError = settings.ntfyTopic.isNotBlank() && !settings.ntfyTopicValid,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(onClick = { vm.update { it.copy(ntfyTopic = NtfyNotifier.generateTopic()) } }) {
                    Text("Сгенерировать случайное сложное имя")
                }
                SmallText("Для открытого топика выберите случайное имя. У закрытого топика доступ задаётся в аккаунте ntfy.")
                OutlinedTextField(
                    value = settings.ntfyToken,
                    onValueChange = { token -> vm.update { it.copy(ntfyToken = token.take(400)) } },
                    label = { Text("Токен доступа ntfy") },
                    supportingText = { Text("Возьмите токен в разделе Account на том же сервере. Для открытого топика поле можно оставить пустым.") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                ChoiceRow(
                    title = "Приоритет",
                    options = NtfyPriority.entries.map { it to it.title },
                    selected = settings.ntfyPriority,
                ) { priority -> vm.update { it.copy(ntfyPriority = priority) } }
                ChoiceRow(
                    title = "Антиспам: не чаще одного push в",
                    options = listOf(1 to "1 мин", 3 to "3 мин", 5 to "5 мин", 10 to "10 мин", 15 to "15 мин"),
                    selected = settings.ntfyCooldownMinutes,
                ) { minutes -> vm.update { it.copy(ntfyCooldownMinutes = minutes) } }
                SwitchRow("Отправлять пики только в выбранные часы", settings.ntfyNightOnly) { nightOnly ->
                    vm.update { it.copy(ntfyNightOnly = nightOnly) }
                }
                SmallText("Расписание и антиспам относятся к пикам шума. Оповещения о свободном месте отправляются в любое время.")
                if (settings.ntfyNightOnly) {
                    HourSlider(label = "С", hour = settings.ntfyWindowStartHour) { hour ->
                        vm.update { it.copy(ntfyWindowStartHour = hour) }
                    }
                    HourSlider(label = "До", hour = settings.ntfyWindowEndHour) { hour ->
                        vm.update { it.copy(ntfyWindowEndHour = hour) }
                    }
                }
                Button(onClick = { vm.sendTestNotification() }, modifier = Modifier.fillMaxWidth()) {
                    Text("Отправить тестовое уведомление")
                }
                val ntfyState = ntfy
                val status = when {
                    ntfyState.sending -> "Отправка…"
                    ntfyState.lastError != null -> "Ошибка: ${ntfyState.lastError}"
                    ntfyState.lastSuccessAt != null -> "Доставлено в ${Fmt.time(ntfyState.lastSuccessAt)}"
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

            Section("Фоновая работа") {
                SwitchRow("Запускать запись после перезагрузки", settings.autoStartOnBoot) { autoStart ->
                    vm.update { it.copy(autoStartOnBoot = autoStart) }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Оптимизация батареи", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            if (batteryOptimized) "Приложение исключено — запись не усыпляется" else "Не исключено — Android может усыпить запись",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (batteryOptimized) Ok else Alert,
                        )
                    }
                    if (!batteryOptimized) {
                        TextButton(onClick = { activity?.let(vm::requestIgnoreBatteryOptimizations) }) {
                            Text("Разрешить")
                        }
                    }
                }
                SmallText(
                    "На Xiaomi/Huawei/Honor дополнительно включите «Автозапуск» и закрепите приложение " +
                        "в недавних задачах — их оболочки убивают фоновые службы иначе, чем «чистый» Android.",
                )
                if (phase != ServicePhase.STOPPED) {
                    OutlinedButton(onClick = { vm.stopService() }, modifier = Modifier.fillMaxWidth()) {
                        Text("Остановить службу и веб-сервер")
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
private fun SwitchRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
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
        label = { Text("Порт") },
        supportingText = { Text("По умолчанию 8080. Изменение применяется сразу") },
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
private fun SmallText(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
