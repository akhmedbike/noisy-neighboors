package com.nightwatch.noise.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Кто даёт службе право на камеру и микрофон (Android 11+ не отдаёт их службе, запущенной из фона).
 * От решения зависит, запустится ли движок вообще — на Android 11–13 иначе получилась бы «запись» тишины.
 */
class CaptureAccessTest {
    private fun blocked(trigger: StartTrigger, uiVisible: Boolean = false, trusted: Boolean = false) =
        CaptureAccess.isBackgroundStartBlocked(trigger, uiVisible, trusted)

    private fun trustAfter(trigger: StartTrigger, uiVisible: Boolean = false, previouslyTrusted: Boolean = false, wasRecording: Boolean = false) =
        CaptureAccess.startGrantsTrust(trigger, uiVisible, previouslyTrusted, wasRecording)

    @Test
    fun appOnScreenAndNotificationGiveCaptureAccess() {
        assertFalse(blocked(StartTrigger.ACTIVITY, uiVisible = false))
        assertFalse(blocked(StartTrigger.NOTIFICATION))
        assertTrue(trustAfter(StartTrigger.ACTIVITY))
        assertTrue(trustAfter(StartTrigger.NOTIFICATION))
    }

    @Test
    fun bootAndPackageReplaceNeverGiveCaptureAccess() {
        // Самый частый источник сбоя: после перезагрузки телефон «записывал» тишину
        assertTrue(blocked(StartTrigger.SYSTEM))
        assertTrue(blocked(StartTrigger.SYSTEM, uiVisible = true))
        assertTrue(blocked(StartTrigger.SYSTEM, trusted = true))
        assertFalse(trustAfter(StartTrigger.SYSTEM, uiVisible = true, previouslyTrusted = true))
    }

    @Test
    fun remoteStartNeedsAppOnScreenOrServiceStartedFromApp() {
        assertTrue(blocked(StartTrigger.REMOTE, uiVisible = false, trusted = false))
        assertFalse(blocked(StartTrigger.REMOTE, uiVisible = true, trusted = false))
        // Службу уже запускали с экрана приложения: право закреплено и после ухода приложения в фон
        assertFalse(blocked(StartTrigger.REMOTE, uiVisible = false, trusted = true))
    }

    @Test
    fun remoteStartFromVisibleAppMakesServiceTrusted() {
        assertTrue(trustAfter(StartTrigger.REMOTE, uiVisible = true))
        assertTrue(trustAfter(StartTrigger.REMOTE, uiVisible = false, previouslyTrusted = true))
        assertFalse(trustAfter(StartTrigger.REMOTE, uiVisible = false, previouslyTrusted = false))
    }

    @Test
    fun systemRestartKeepsOnlyAnEarlierRight() {
        // Запись шла — право у службы было; отложенная запись после перезапуска не должна превращаться в «идущую»
        assertFalse(blocked(StartTrigger.RESTART, trusted = true))
        assertTrue(blocked(StartTrigger.RESTART, trusted = false))
        assertTrue(trustAfter(StartTrigger.RESTART, wasRecording = true))
        assertFalse(trustAfter(StartTrigger.RESTART, wasRecording = false, previouslyTrusted = true))
    }
}
