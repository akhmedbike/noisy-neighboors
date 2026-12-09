package com.nightwatch.noise.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.nightwatch.noise.App

/**
 * После перезагрузки или обновления APK поднимает службу, если она работала до этого.
 *
 * Запись отсюда не возобновится сама: служба, запущенная из фона, не получает камеру и микрофон
 * (Android 11+). Она останется веб-сервером, покажет уведомление и продолжит запись, как только
 * откроют приложение или нажмут «Продолжить запись».
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val settings = App.graph(context).settings
        if (settings.state.value.recordingSchedule.enabled) {
            settings.scheduleArmed = false
            RecorderControl.send(context, RecordService.ACTION_START_WEB)
            return
        }
        val resumeRecording = settings.recordingDesired
        if (!resumeRecording && !settings.state.value.autoStartOnBoot) return
        if (resumeRecording) RecorderControl.resumeAfterSystemStart(context) else RecorderControl.send(context, RecordService.ACTION_START_WEB)
    }
}
