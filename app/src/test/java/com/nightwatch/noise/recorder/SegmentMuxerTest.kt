package com.nightwatch.noise.recorder

import android.media.MediaFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Решения муксера о длительности и судьбе сегмента — чистые функции, им не нужен настоящий MediaMuxer. */
class SegmentMuxerTest {
    private val audioFrameUs = 1_000_000L * 1024 / 48_000 // один кадр AAC-LC: 1024 отсчёта
    private val videoFrameUs = 1_000_000L / 15

    @Test
    fun durationIsReportedInMillisecondsNotMicroseconds() {
        // Регрессия: 5 кадров AAC (PTS 0…85332 мкс) попадали в индекс как «85332 мс»
        val duration = SegmentMuxer.segmentDurationMs(
            firstPtsUs = longArrayOf(-1L, 0L),
            lastPtsUs = longArrayOf(-1L, 4 * audioFrameUs),
            frameUs = longArrayOf(0L, audioFrameUs),
        )
        assertEquals(107L, duration)
    }

    @Test
    fun durationIncludesTheLastFrameItself() {
        val frames = 2812L // ровно минута звука
        val duration = SegmentMuxer.segmentDurationMs(
            firstPtsUs = longArrayOf(-1L, 0L),
            lastPtsUs = longArrayOf(-1L, (frames - 1) * audioFrameUs),
            frameUs = longArrayOf(0L, audioFrameUs),
        )
        assertEquals(59_988L, duration) // без учёта последнего кадра вышло бы 59 967
    }

    @Test
    fun durationRunsFromEarliestStartToLatestEndAcrossTracks() {
        // Видео открылось на 300 мс позже звука и закончилось раньше
        assertEquals(
            1121L,
            SegmentMuxer.segmentDurationMs(
                firstPtsUs = longArrayOf(300_000L, 0L),
                lastPtsUs = longArrayOf(1_000_000L, 1_100_000L),
                frameUs = longArrayOf(videoFrameUs, audioFrameUs),
            ),
        )
        assertEquals(
            5067L,
            SegmentMuxer.segmentDurationMs(
                firstPtsUs = longArrayOf(300_000L, 0L),
                lastPtsUs = longArrayOf(5_000_000L, 1_100_000L),
                frameUs = longArrayOf(videoFrameUs, audioFrameUs),
            ),
        )
    }

    @Test
    fun segmentWithoutSamplesHasZeroDuration() {
        assertEquals(
            0L,
            SegmentMuxer.segmentDurationMs(longArrayOf(-1L, -1L), longArrayOf(-1L, -1L), longArrayOf(0L, 0L)),
        )
    }

    @Test
    fun nominalFrameLengthFallsBackWhenFormatIsSilent() {
        val empty = MediaFormat()
        assertEquals(21_333L, SegmentMuxer.nominalFrameUs(Tracks.AUDIO, empty))
        assertEquals(33_333L, SegmentMuxer.nominalFrameUs(Tracks.VIDEO, empty))
    }

    @Test
    fun videoSegmentWithoutFramesIsDiscardedOnlyWhenInterrupted() {
        // Камера не завелась: движок гасится аварией — огрызок со звуком не нужен
        assertFalse(SegmentMuxer.shouldKeepSegment(finalized = true, videoExpected = true, videoInFile = false, interrupted = true))
        // То же, но пользователь остановил сам: звук в файле — доказательство, храним
        assertTrue(SegmentMuxer.shouldKeepSegment(finalized = true, videoExpected = true, videoInFile = false, interrupted = false))
    }

    @Test
    fun finalizedSegmentWithVideoOrAudioRecordingIsAlwaysKept() {
        assertTrue(SegmentMuxer.shouldKeepSegment(finalized = true, videoExpected = true, videoInFile = true, interrupted = true))
        assertTrue(SegmentMuxer.shouldKeepSegment(finalized = true, videoExpected = true, videoInFile = true, interrupted = false))
        assertTrue(SegmentMuxer.shouldKeepSegment(finalized = true, videoExpected = false, videoInFile = false, interrupted = true))
        assertTrue(SegmentMuxer.shouldKeepSegment(finalized = true, videoExpected = false, videoInFile = false, interrupted = false))
    }

    @Test
    fun segmentThatMuxerCouldNotFinalizeIsDiscarded() {
        // Без moov-atom файл не воспроизвести
        assertFalse(SegmentMuxer.shouldKeepSegment(finalized = false, videoExpected = true, videoInFile = true, interrupted = false))
        assertFalse(SegmentMuxer.shouldKeepSegment(finalized = false, videoExpected = false, videoInFile = false, interrupted = false))
    }
}
