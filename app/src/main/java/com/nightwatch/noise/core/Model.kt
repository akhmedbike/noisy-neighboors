package com.nightwatch.noise.core

enum class RecordMode(val title: String) {
    VIDEO_AUDIO("Видео + звук"),
    AUDIO_ONLY("Только звук"),
}

enum class CameraFacing(val title: String) {
    BACK("Основная"),
    FRONT("Фронтальная"),
}

/** Лимит архива: доля диска либо фиксированный объём. */
enum class StorageLimit(val title: String) {
    AUTO_80("80% диска"),
    GB_4("4 ГБ"),
    GB_8("8 ГБ"),
    GB_16("16 ГБ"),
    GB_32("32 ГБ");

    fun limitBytes(totalBytes: Long): Long = when (this) {
        AUTO_80 -> totalBytes / 10 * 8
        GB_4 -> 4L shl 30
        GB_8 -> 8L shl 30
        GB_16 -> 16L shl 30
        GB_32 -> 32L shl 30
    }
}

enum class NtfyPriority(val wire: String, val value: Int, val title: String) {
    DEFAULT("default", 3, "Обычный"),
    HIGH("high", 4, "Высокий"),
    URGENT("urgent", 5, "Срочный"),
}

enum class ServicePhase {
    /** Служба не запущена. */
    STOPPED,
    /** Веб-сервер работает, запись остановлена. */
    WEB_ONLY,
    STARTING,
    RECORDING,
    STOPPING,
}

enum class RecordingKind(val extension: String, val contentType: String, val title: String) {
    VIDEO("mp4", "video/mp4", "Видео + звук"),
    AUDIO("m4a", "audio/mp4", "Только звук"),
}
