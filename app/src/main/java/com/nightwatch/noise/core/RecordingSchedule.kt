package com.nightwatch.noise.core

import java.time.LocalTime

/** Повторяется ежедневно по часам записывающего телефона. Конец окна не включён. */
data class RecordingSchedule(
    val enabled: Boolean = false,
    val startMinute: Int = 23 * 60,
    val endMinute: Int = 7 * 60,
) {
    fun isValid(): Boolean = startMinute in 0 until 1440 && endMinute in 0 until 1440 && startMinute != endMinute

    fun shouldRecord(time: LocalTime): Boolean {
        if (!enabled || !isValid()) return false
        val minute = time.hour * 60 + time.minute
        return if (startMinute < endMinute) minute in startMinute until endMinute else minute >= startMinute || minute < endMinute
    }
}
