package com.nightwatch.noise.core

import kotlinx.coroutines.flow.MutableStateFlow

data class BatteryState(
    val level: Int = -1,
    val charging: Boolean = false,
    val acPlugged: Boolean = false,
    val usbPlugged: Boolean = false,
    val present: Boolean = true,
)

data class NtfyState(
    val lastSuccessAt: Long? = null,
    val lastError: String? = null,
    val sending: Boolean = false,
)

data class StorageUsage(
    val archiveBytes: Long,
    val limitBytes: Long,
    val freeBytes: Long,
    val totalBytes: Long,
    val lockedBytes: Long,
    val recordingCount: Int,
)

/**
 * Общее состояние регистратора: служба пишет сюда, экран и веб-сервер читают.
 * Все поля — StateFlow, поэтому обновлять их безопасно из любого потока.
 */
class RecorderHub {
    val phase = MutableStateFlow(ServicePhase.STOPPED)
    val scheduleReady = MutableStateFlow(false)
    val currentFile = MutableStateFlow<String?>(null)
    val segmentStartedAt = MutableStateFlow<Long?>(null)

    /** Длина сегмента текущей записи в секундах — та, с которой реально пишет движок; 0 — записи нет. */
    val segmentDurationSec = MutableStateFlow(0)
    val noiseDb = MutableStateFlow<Float?>(null)
    val lastNoiseEvent = MutableStateFlow<NoiseEventRecord?>(null)
    val audioSource = MutableStateFlow<String?>(null)
    val videoInfo = MutableStateFlow<String?>(null)
    val ntfy = MutableStateFlow(NtfyState())
    val localUrl = MutableStateFlow<String?>(null)
    val battery = MutableStateFlow(BatteryState())
    val storage = MutableStateFlow<StorageUsage?>(null)
    val lastError = MutableStateFlow<String?>(null)
    val serverError = MutableStateFlow<String?>(null)
    /** Запись запрошена, но система не дала открыть камеру/микрофон из фона (бывает после перезагрузки). */
    val pendingAutoStart = MutableStateFlow(false)
    /** Экран приложения сейчас на виду — только тогда команда из браузера даёт службе право на камеру и микрофон. */
    val uiVisible = MutableStateFlow(false)
    /** Следующая попытка запуска после ошибки, в мс эпохи; null — если ошибок нет. */
    val retryAt = MutableStateFlow<Long?>(null)
}
