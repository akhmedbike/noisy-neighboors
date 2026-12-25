package com.nightwatch.noise.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class Settings(
    val recordMode: RecordMode = RecordMode.VIDEO_AUDIO,
    val cameraFacing: CameraFacing = CameraFacing.BACK,
    /** Поворот видеокадра: null — автоматически по ориентации сенсора, иначе 0/90/180/270. */
    val videoRotation: Int? = null,
    val segmentMinutes: Int = 15,
    val cleanupIntervalDays: Int = 0,
    val retentionDays: Int = 7,
    val storageLimit: StorageLimit = StorageLimit.AUTO_80,
    val noiseThresholdDb: Int = -35,
    val serverEnabled: Boolean = true,
    val serverPort: Int = 8080,
    val serverPin: String = "",
    val autoStartOnBoot: Boolean = true,
    val recordingSchedule: RecordingSchedule = RecordingSchedule(),
    val ntfyEnabled: Boolean = false,
    val ntfyServerUrl: String = "https://ntfy.sh",
    val ntfyTopic: String = "",
    val ntfyToken: String = "",
    val ntfyPriority: NtfyPriority = NtfyPriority.HIGH,
    val ntfyCooldownMinutes: Int = 3,
    val ntfyNightOnly: Boolean = false,
    val ntfyWindowStartHour: Int = 22,
    val ntfyWindowEndHour: Int = 9,
) {
    /** Настройки, которые нельзя применить «на лету»: для их смены конвейер записи перезапускается. */
    fun requiresEngineRestart(other: Settings): Boolean =
        recordMode != other.recordMode ||
            cameraFacing != other.cameraFacing ||
            videoRotation != other.videoRotation ||
            segmentMinutes != other.segmentMinutes

    val ntfyTopicValid: Boolean
        get() = ntfyTopic.isNotBlank() && TOPIC_REGEX.matches(ntfyTopic.trim())
}

private val TOPIC_REGEX = Regex("^[a-zA-Z0-9_-]{1,64}$")

/** Настройки приложения поверх SharedPreferences с реактивным снимком. */
class AppSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(readAll())
    val state: StateFlow<Settings> = _state.asStateFlow()

    /** Признак того, что пользователь хочет вести запись: переживает перезапуск процесса и перезагрузку. */
    val recordingDesired: Boolean
        get() = prefs.getBoolean(KEY_RECORDING_DESIRED, false)

    /** Запись отложена: система не дала камеру и микрофон, пока пользователь не откроет приложение. */
    val recordingDeferred: Boolean
        get() = prefs.getBoolean(KEY_RECORDING_DEFERRED, false)

    /** Используется только при START_STICKY; после перезагрузки доверие нужно получить заново. */
    var scheduleArmed: Boolean
        get() = prefs.getBoolean(KEY_SCHEDULE_ARMED, false)
        set(value) { prefs.edit().putBoolean(KEY_SCHEDULE_ARMED, value).commit() }

    @Synchronized
    fun updateRecordingSchedule(transform: (RecordingSchedule) -> RecordingSchedule): Boolean {
        val current = _state.value.recordingSchedule
        val schedule = transform(current)
        if (!schedule.isValid()) return false
        if (schedule == current) return true
        // Веб-интерфейс подтверждает обновление, только когда оно переживёт гибель процесса.
        val saved = prefs.edit()
            .putBoolean(KEY_SCHEDULE_ENABLED, schedule.enabled)
            .putInt(KEY_SCHEDULE_START, schedule.startMinute)
            .putInt(KEY_SCHEDULE_END, schedule.endMinute)
            .commit()
        if (saved) _state.value = _state.value.copy(recordingSchedule = schedule)
        return saved
    }

    fun setRecordingRequest(desired: Boolean, deferred: Boolean = false) {
        prefs.edit()
            .putBoolean(KEY_RECORDING_DESIRED, desired)
            .putBoolean(KEY_RECORDING_DEFERRED, deferred)
            .apply()
    }

    var lowStorageNotificationShown: Boolean
        get() = prefs.getBoolean(KEY_LOW_STORAGE_NOTIFICATION_SHOWN, false)
        set(value) = prefs.edit().putBoolean(KEY_LOW_STORAGE_NOTIFICATION_SHOWN, value).apply()

    var lowStoragePushDelivered: Boolean
        get() = prefs.getBoolean(KEY_LOW_STORAGE_PUSH_DELIVERED, false)
        set(value) = prefs.edit().putBoolean(KEY_LOW_STORAGE_PUSH_DELIVERED, value).apply()

    @Synchronized
    fun update(transform: (Settings) -> Settings) {
        val next = transform(_state.value)
        prefs.edit()
            .putString(KEY_MODE, next.recordMode.name)
            .putString(KEY_CAMERA, next.cameraFacing.name)
            .putString(KEY_ROTATION, next.videoRotation?.toString().orEmpty())
            .putString(KEY_SEGMENT, next.segmentMinutes.toString())
            .putInt(KEY_CLEANUP_INTERVAL, next.cleanupIntervalDays)
            .putInt(KEY_RETENTION, next.retentionDays)
            .putString(KEY_LIMIT, next.storageLimit.name)
            .putInt(KEY_THRESHOLD, next.noiseThresholdDb)
            .putBoolean(KEY_SERVER_ENABLED, next.serverEnabled)
            .putInt(KEY_PORT, next.serverPort)
            .putString(KEY_PIN, next.serverPin)
            .putBoolean(KEY_AUTO_BOOT, next.autoStartOnBoot)
            .putBoolean(KEY_NTFY_ENABLED, next.ntfyEnabled)
            .putString(KEY_NTFY_URL, next.ntfyServerUrl)
            .putString(KEY_NTFY_TOPIC, next.ntfyTopic)
            .putString(KEY_NTFY_TOKEN, next.ntfyToken)
            .putString(KEY_NTFY_PRIORITY, next.ntfyPriority.name)
            .putInt(KEY_NTFY_COOLDOWN, next.ntfyCooldownMinutes)
            .putBoolean(KEY_NTFY_NIGHT, next.ntfyNightOnly)
            .putInt(KEY_NTFY_START, next.ntfyWindowStartHour)
            .putInt(KEY_NTFY_END, next.ntfyWindowEndHour)
            .apply()
        _state.value = readAll()
    }

    private fun readAll(): Settings {
        val p = prefs
        return Settings(
            recordMode = enumOf(p.getString(KEY_MODE, null), RecordMode.VIDEO_AUDIO),
            cameraFacing = enumOf(p.getString(KEY_CAMERA, null), CameraFacing.BACK),
            videoRotation = p.getString(KEY_ROTATION, null)?.toIntOrNull()?.takeIf { it in setOf(0, 90, 180, 270) },
            segmentMinutes = p.getString(KEY_SEGMENT, "15")?.toIntOrNull()?.takeIf { it == 10 || it == 15 } ?: 15,
            cleanupIntervalDays = p.getInt(KEY_CLEANUP_INTERVAL, 0).takeIf { it in listOf(1, 3, 7) } ?: 0,
            retentionDays = p.getInt(KEY_RETENTION, 7).takeIf { it > 0 } ?: 7,
            storageLimit = enumOf(p.getString(KEY_LIMIT, null), StorageLimit.AUTO_80),
            noiseThresholdDb = p.getInt(KEY_THRESHOLD, -35).coerceIn(-60, -10),
            serverEnabled = p.getBoolean(KEY_SERVER_ENABLED, true),
            serverPort = p.getInt(KEY_PORT, 8080).coerceIn(1024, 65535),
            serverPin = p.getString(KEY_PIN, "").orEmpty(),
            autoStartOnBoot = p.getBoolean(KEY_AUTO_BOOT, true),
            recordingSchedule = RecordingSchedule(
                enabled = p.getBoolean(KEY_SCHEDULE_ENABLED, false),
                startMinute = p.getInt(KEY_SCHEDULE_START, 23 * 60),
                endMinute = p.getInt(KEY_SCHEDULE_END, 7 * 60),
            ).let { if (it.isValid()) it else RecordingSchedule() },
            ntfyEnabled = p.getBoolean(KEY_NTFY_ENABLED, false),
            ntfyServerUrl = p.getString(KEY_NTFY_URL, "https://ntfy.sh").orEmpty(),
            ntfyTopic = p.getString(KEY_NTFY_TOPIC, "").orEmpty(),
            ntfyToken = p.getString(KEY_NTFY_TOKEN, "").orEmpty(),
            ntfyPriority = enumOf(p.getString(KEY_NTFY_PRIORITY, null), NtfyPriority.HIGH),
            ntfyCooldownMinutes = p.getInt(KEY_NTFY_COOLDOWN, 3).coerceIn(1, 60),
            ntfyNightOnly = p.getBoolean(KEY_NTFY_NIGHT, false),
            ntfyWindowStartHour = p.getInt(KEY_NTFY_START, 22).coerceIn(0, 23),
            ntfyWindowEndHour = p.getInt(KEY_NTFY_END, 9).coerceIn(0, 23),
        )
    }

    private inline fun <reified T : Enum<T>> enumOf(name: String?, default: T): T =
        name?.let { runCatching { enumValueOf<T>(it) }.getOrNull() } ?: default

    private companion object {
        const val PREFS_NAME = "nightwatch_settings"
        const val KEY_RECORDING_DESIRED = "recording_desired"
        const val KEY_RECORDING_DEFERRED = "recording_deferred"
        const val KEY_LOW_STORAGE_NOTIFICATION_SHOWN = "low_storage_notification_shown"
        const val KEY_LOW_STORAGE_PUSH_DELIVERED = "low_storage_push_delivered"
        const val KEY_MODE = "record_mode"
        const val KEY_CAMERA = "camera_facing"
        const val KEY_ROTATION = "video_rotation"
        const val KEY_SEGMENT = "segment_minutes"
        const val KEY_CLEANUP_INTERVAL = "cleanup_interval_days"
        const val KEY_RETENTION = "retention_days"
        const val KEY_LIMIT = "storage_limit"
        const val KEY_THRESHOLD = "noise_threshold_db"
        const val KEY_SERVER_ENABLED = "server_enabled"
        const val KEY_PORT = "server_port"
        const val KEY_PIN = "server_pin"
        const val KEY_AUTO_BOOT = "auto_start_on_boot"
        const val KEY_SCHEDULE_ARMED = "schedule_armed"
        const val KEY_SCHEDULE_ENABLED = "schedule_enabled"
        const val KEY_SCHEDULE_START = "schedule_start_minute"
        const val KEY_SCHEDULE_END = "schedule_end_minute"
        const val KEY_NTFY_ENABLED = "ntfy_enabled"
        const val KEY_NTFY_URL = "ntfy_url"
        const val KEY_NTFY_TOPIC = "ntfy_topic"
        const val KEY_NTFY_TOKEN = "ntfy_token"
        const val KEY_NTFY_PRIORITY = "ntfy_priority"
        const val KEY_NTFY_COOLDOWN = "ntfy_cooldown"
        const val KEY_NTFY_NIGHT = "ntfy_night_only"
        const val KEY_NTFY_START = "ntfy_start_hour"
        const val KEY_NTFY_END = "ntfy_end_hour"
    }
}
