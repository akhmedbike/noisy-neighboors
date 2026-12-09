package com.nightwatch.noise.service

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/** Точки входа для экранов: команды службе через Intent'ы, без привязки (binding). */
object RecorderControl {
    /** Команда «записывать» с экрана приложения: приложение на виду, и служба получает право на камеру и микрофон. */
    fun startRecording(context: Context) = send(
        context,
        RecordService.ACTION_START_RECORDING,
        Intent().putExtra(RecordService.EXTRA_TRIGGER, StartTrigger.ACTIVITY.name),
    )

    fun stopRecording(context: Context) = send(context, RecordService.ACTION_STOP_RECORDING)
    fun stopService(context: Context) = send(context, RecordService.ACTION_STOP_SERVICE)

    fun applySchedule(context: Context) = send(
        context,
        RecordService.ACTION_APPLY_SCHEDULE,
        Intent().putExtra(RecordService.EXTRA_TRIGGER, StartTrigger.ACTIVITY.name),
    )

    /** Служба, если запущена, применит новые настройки; при [restartEngine] конвейер записи перезапустится. */
    fun settingsChanged(context: Context, restartEngine: Boolean) {
        send(
            context,
            RecordService.ACTION_SETTINGS_CHANGED,
            Intent().putExtra(RecordService.EXTRA_RESTART_ENGINE, restartEngine),
        )
    }

    /**
     * Возобновляет запись после загрузки телефона или обновления APK. Служба, поднятая из фона, не получит
     * камеру и микрофон: она останется веб-сервером и попросит открыть приложение.
     */
    fun resumeAfterSystemStart(context: Context) = send(
        context,
        RecordService.ACTION_START_RECORDING,
        Intent().putExtra(RecordService.EXTRA_TRIGGER, StartTrigger.SYSTEM.name),
    )

    fun send(context: Context, action: String, extras: Intent? = null) {
        val app = context.applicationContext
        val intent = Intent(app, RecordService::class.java).setAction(action)
        extras?.let { intent.putExtras(it) }
        ContextCompat.startForegroundService(app, intent)
    }
}
