package com.nightwatch.noise.core

import com.nightwatch.noise.util.interfaceText

enum class RecordMode(private val english: String, private val russian: String) {
    VIDEO_AUDIO("Video + audio", "Видео + звук"),
    AUDIO_ONLY("Audio only", "Только звук");

    val title: String get() = interfaceText(english, russian)
}

enum class CameraFacing(private val english: String, private val russian: String) {
    BACK("Rear", "Основная"),
    FRONT("Front", "Фронтальная");

    val title: String get() = interfaceText(english, russian)
}

/** Лимит архива: доля диска либо фиксированный объём. */
enum class StorageLimit(private val english: String, private val russian: String) {
    AUTO_80("80% of storage", "80% диска"),
    GB_4("4 GB", "4 ГБ"),
    GB_8("8 GB", "8 ГБ"),
    GB_16("16 GB", "16 ГБ"),
    GB_32("32 GB", "32 ГБ");

    val title: String get() = interfaceText(english, russian)

    fun limitBytes(totalBytes: Long): Long = when (this) {
        AUTO_80 -> totalBytes / 10 * 8
        GB_4 -> 4L shl 30
        GB_8 -> 8L shl 30
        GB_16 -> 16L shl 30
        GB_32 -> 32L shl 30
    }
}

enum class NtfyPriority(val wire: String, val value: Int, private val english: String, private val russian: String) {
    DEFAULT("default", 3, "Normal", "Обычный"),
    HIGH("high", 4, "High", "Высокий"),
    URGENT("urgent", 5, "Urgent", "Срочный");

    val title: String get() = interfaceText(english, russian)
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

enum class RecordingKind(val extension: String, val contentType: String, private val mode: RecordMode) {
    VIDEO("mp4", "video/mp4", RecordMode.VIDEO_AUDIO),
    AUDIO("m4a", "audio/mp4", RecordMode.AUDIO_ONLY);

    val title: String get() = mode.title
}
