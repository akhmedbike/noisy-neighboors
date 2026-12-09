package com.nightwatch.noise.service

/**
 * Откуда пришла команда «записывать».
 *
 * Начиная с Android 11 служба, запущенная из фона, не получает камеру и микрофон, даже если все
 * разрешения выданы: система смотрит на то, из какого состояния приложение обратилось к службе.
 * Приложение на экране и нажатие на уведомление такое право дают; загрузка телефона и обновление APK — нет.
 */
enum class StartTrigger {
    /** Кнопка в приложении или его выход на экран, когда запись отложена. */
    ACTIVITY,

    /** Кнопка в уведомлении службы. */
    NOTIFICATION,

    /** Веб-интерфейс. */
    REMOTE,

    SCHEDULE,

    /** Загрузка телефона или обновление APK ([BootReceiver]). */
    SYSTEM,

    /** Служба перезапущена системой после гибели процесса (Intent == null). */
    RESTART,
}

/** Решения о праве службы на камеру и микрофон — чистые, без Android, чтобы их можно было проверить на JVM. */
object CaptureAccess {

    /**
     * Не даёт ли источник команды права на камеру и микрофон.
     *
     * На Android 11–13 отказ системы тихий: служба поднимается, но пишет тишину, поэтому решение нужно принять
     * заранее. На Android 14+ система дополнительно проверяет права при смене типа службы.
     *
     * @param uiVisible приложение сейчас на экране
     * @param trusted за службой уже закреплено право на камеру и микрофон — её запускали с экрана приложения
     *   или кнопкой уведомления (для [StartTrigger.RESTART] — запись шла до гибели процесса)
     */
    fun isBackgroundStartBlocked(trigger: StartTrigger, uiVisible: Boolean, trusted: Boolean): Boolean = when (trigger) {
        StartTrigger.ACTIVITY, StartTrigger.NOTIFICATION -> false
        StartTrigger.REMOTE -> !uiVisible && !trusted
        StartTrigger.SYSTEM -> true
        StartTrigger.RESTART, StartTrigger.SCHEDULE -> !trusted
    }

    /**
     * Закрепляет ли этот запуск службы право на камеру и микрофон. Система решает это один раз — в момент
     * `startForegroundService()`: если службу запустило приложение, которое было на экране, она сохраняет
     * право и после ухода приложения в фон.
     *
     * @param wasRecording до перезапуска службы системой запись шла (не была отложена)
     */
    fun startGrantsTrust(trigger: StartTrigger, uiVisible: Boolean, previouslyTrusted: Boolean, wasRecording: Boolean): Boolean =
        when (trigger) {
            StartTrigger.ACTIVITY, StartTrigger.NOTIFICATION -> true
            StartTrigger.REMOTE -> uiVisible || previouslyTrusted
            StartTrigger.SYSTEM -> false
            StartTrigger.RESTART -> wasRecording
            StartTrigger.SCHEDULE -> previouslyTrusted
        }
}
