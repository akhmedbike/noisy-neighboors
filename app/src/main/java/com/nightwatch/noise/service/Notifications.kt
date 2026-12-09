package com.nightwatch.noise.service

import com.nightwatch.noise.util.interfaceText
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.nightwatch.noise.MainActivity
import com.nightwatch.noise.R
import com.nightwatch.noise.util.Fmt

/** Каналы и сборка уведомлений службы. */
object Notifications {
    const val MAIN_ID = 1001
    const val LOW_STORAGE_ID = 1002
    private const val CHANNEL_RECORD = "record"
    private const val CHANNEL_SERVER = "server"
    private const val CHANNEL_BLOCKED = "blocked"
    private const val CHANNEL_STORAGE = "storage"

    data class Action(val title: String, val intentAction: String)

    data class Spec(
        val title: String,
        val text: CharSequence,
        val recording: Boolean,
        val actions: List<Action> = emptyList(),
        /** Требует вмешательства пользователя: не беззвучное, на заметном канале. */
        val alerting: Boolean = false,
    )

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_RECORD, interfaceText("Noise recording", "Запись шума"), NotificationManager.IMPORTANCE_LOW).apply {
                description = interfaceText("Ongoing notification while recording", "Постоянное уведомление во время записи")
                setShowBadge(false)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_SERVER, interfaceText("Web archive", "Веб-архив"), NotificationManager.IMPORTANCE_MIN).apply {
                description = interfaceText("Local recording archive", "Локальный веб-сервер архива записей")
                setShowBadge(false)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_BLOCKED, interfaceText("Recording blocked", "Запись заблокирована"), NotificationManager.IMPORTANCE_HIGH).apply {
                description = interfaceText("Open NightWatch to grant camera and microphone access", "Запись запрошена, но Android не даёт камеру и микрофон — нужно открыть приложение")
                setShowBadge(false)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_STORAGE, interfaceText("Free space", "Свободное место"), NotificationManager.IMPORTANCE_HIGH).apply {
                description = interfaceText("Alert when 2 GB or less is available for recordings", "Предупреждение, когда для записей остаётся 2 ГБ свободного места или меньше")
                setShowBadge(false)
            },
        )
    }

    fun showLowStorage(context: Context, freeBytes: Long): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled() ||
            manager.getNotificationChannel(CHANNEL_STORAGE)?.importance == NotificationManager.IMPORTANCE_NONE
        ) return false
        val text = interfaceText("${Fmt.bytes(freeBytes)} free on the device storing the NightWatch archive.", "Свободно ${Fmt.bytes(freeBytes)} на накопителе с архивом NightWatch.")
        val notification = NotificationCompat.Builder(context, CHANNEL_STORAGE)
            .setSmallIcon(R.drawable.ic_stat_record)
            .setContentTitle(interfaceText("Recording storage is low", "Мало места для записей"))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openApp(context))
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .build()
        manager.notify(LOW_STORAGE_ID, notification)
        return true
    }

    fun build(context: Context, spec: Spec): Notification {
        val channel = when {
            spec.recording -> CHANNEL_RECORD
            spec.alerting -> CHANNEL_BLOCKED
            else -> CHANNEL_SERVER
        }
        val priority = when {
            spec.alerting -> NotificationCompat.PRIORITY_HIGH
            spec.recording -> NotificationCompat.PRIORITY_LOW
            else -> NotificationCompat.PRIORITY_MIN
        }
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_record)
            .setContentTitle(spec.title)
            .setContentText(spec.text)
            .setContentIntent(openApp(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(!spec.alerting)
            .setStyle(NotificationCompat.BigTextStyle().bigText(spec.text))
            .setShowWhen(false)
            .setCategory(if (spec.alerting) NotificationCompat.CATEGORY_ERROR else NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(priority)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        for ((title, intentAction) in spec.actions) {
            builder.addAction(0, title, actionIntent(context, intentAction))
        }
        return builder.build()
    }

    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP,
        ),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /**
     * Команды из уведомления приходят в уже работающую службу — поэтому getForegroundService, а не getService.
     * Старт помечаем источником [StartTrigger.NOTIFICATION]: нажатие на уведомление даёт службе право
     * на камеру и микрофон, в отличие от запуска той же службы из фона.
     */
    private fun actionIntent(context: Context, action: String): PendingIntent {
        val intent = Intent(context, RecordService::class.java).setAction(action)
        if (action == RecordService.ACTION_START_RECORDING) {
            intent.putExtra(RecordService.EXTRA_TRIGGER, StartTrigger.NOTIFICATION.name)
        }
        return PendingIntent.getForegroundService(
            context,
            action.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
