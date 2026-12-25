package com.nightwatch.noise.server

import com.nightwatch.noise.core.Recording
import com.nightwatch.noise.core.RecordingKind
import kotlinx.serialization.Serializable

@Serializable
data class StorageDto(
    val archiveBytes: Long,
    val limitBytes: Long,
    val freeBytes: Long,
    val totalBytes: Long,
    val lockedBytes: Long,
    val recordingCount: Int,
)

@Serializable
data class BatteryDto(
    val level: Int,
    val charging: Boolean,
    val acPlugged: Boolean,
    val usbPlugged: Boolean,
)

@Serializable
data class ServerDto(
    val url: String?,
    val port: Int,
    val authRequired: Boolean,
    val error: String? = null,
)

@Serializable
data class NtfyDto(
    val enabled: Boolean,
    val topicConfigured: Boolean,
    val priority: String,
    val cooldownMinutes: Int,
    val nightOnly: Boolean,
    val windowStartHour: Int,
    val windowEndHour: Int,
    val lastSuccessAt: Long? = null,
    val lastError: String? = null,
    val sending: Boolean = false,
)

@Serializable
data class DeviceDto(
    val model: String,
    val androidVersion: String,
    val sdkInt: Int,
)

@Serializable
data class NoiseEventDto(
    val startedAt: Long,
    val peakAt: Long,
    val peakDb: Float,
    val durationMs: Long,
    val notified: Boolean,
)

@Serializable
data class ScheduleDto(
    val enabled: Boolean = false,
    val startMinute: Int = 23 * 60,
    val endMinute: Int = 7 * 60,
    val ready: Boolean = false,
)

@Serializable
data class ScheduleRequest(val enabled: Boolean, val startMinute: Int, val endMinute: Int)

@Serializable
data class StatusDto(
    val app: String = "NightWatch",
    val phase: String,
    val recording: Boolean,
    val mode: String,
    val currentFile: String? = null,
    val segmentStartedAt: Long? = null,
    val segmentDurationSec: Int,
    /** Запись запрошена, но Android не даёт камеру и микрофон службе, запущенной из фона: нужно открыть приложение. */
    val blockedBySystem: Boolean = false,
    val schedule: ScheduleDto = ScheduleDto(),
    val audioSource: String? = null,
    val videoInfo: String? = null,
    val noiseDbFs: Float? = null,
    val noiseThresholdDbFs: Int,
    val lastNoiseEvent: NoiseEventDto? = null,
    val storage: StorageDto,
    val battery: BatteryDto,
    val server: ServerDto,
    val ntfy: NtfyDto,
    val device: DeviceDto,
    /** Смещение часового пояса телефона в минутах — браузер показывает время записей как на телефоне. */
    val timeZoneOffsetMinutes: Int,
    val lastError: String? = null,
    val serverTime: Long,
)

@Serializable
data class RecordingDto(
    val name: String,
    val startedAt: Long,
    val durationMs: Long,
    val sizeBytes: Long,
    val locked: Boolean,
    val kind: String,
    val inProgress: Boolean,
    val noiseEventCount: Int,
    val maxNoiseDb: Float? = null,
)

@Serializable
data class LoginRequest(val pin: String)

@Serializable
data class DeleteRequest(val names: Set<String>)

@Serializable
data class DeleteResult(val deleted: Int)

@Serializable
data class LockRequest(val locked: Boolean)

@Serializable
data class OkResponse(val ok: Boolean, val message: String? = null)

@Serializable
data class ErrorResponse(val error: String)

@Serializable
data class AuthStatusDto(val pinRequired: Boolean, val authorized: Boolean)

fun Recording.toDto(): RecordingDto = RecordingDto(
    name = fileName,
    startedAt = startedAt,
    durationMs = durationMs,
    sizeBytes = sizeBytes,
    locked = locked,
    kind = if (kind == RecordingKind.VIDEO) "video" else "audio",
    inProgress = inProgress,
    noiseEventCount = noiseEventCount,
    maxNoiseDb = maxNoiseDb,
)
