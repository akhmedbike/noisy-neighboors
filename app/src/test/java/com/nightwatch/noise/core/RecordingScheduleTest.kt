package com.nightwatch.noise.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalTime

class RecordingScheduleTest {
    @Test
    fun overnightWindowStartsAtElevenAndEndsAtSeven() {
        val schedule = RecordingSchedule(enabled = true)
        for (time in listOf("23:00", "23:59", "00:00", "06:59")) {
            assertTrue(time, schedule.shouldRecord(LocalTime.parse(time)))
        }
        for (time in listOf("07:00", "12:00", "22:59")) {
            assertFalse(time, schedule.shouldRecord(LocalTime.parse(time)))
        }
    }

    @Test
    fun daytimeWindowUsesMinutePrecisionAndDisabledScheduleDoesNotRun() {
        val schedule = RecordingSchedule(true, 8 * 60 + 15, 9 * 60 + 5)
        assertFalse(schedule.shouldRecord(LocalTime.of(8, 14)))
        assertTrue(schedule.shouldRecord(LocalTime.of(8, 15)))
        assertTrue(schedule.shouldRecord(LocalTime.of(9, 4)))
        assertFalse(schedule.shouldRecord(LocalTime.of(9, 5)))
        assertFalse(schedule.copy(enabled = false).shouldRecord(LocalTime.of(8, 30)))
        assertFalse(schedule.copy(endMinute = schedule.startMinute).isValid())
    }
}
