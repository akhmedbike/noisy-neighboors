package com.nightwatch.noise.recorder

import com.nightwatch.noise.core.NoiseEventRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class NoiseDetectorTest {
    private val rate = 48_000
    private var fedFrames = 0L

    private val levels = ArrayList<Float>()
    private val exceedances = ArrayList<Pair<Float, Long>>()
    private val finished = ArrayList<NoiseEventRecord>()
    private var detector = newDetector(-35f)

    private fun newDetector(threshold: Float) = NoiseDetector(
        sampleRate = rate,
        thresholdDb = threshold,
        onLevel = { levels += it },
        onExceeded = { db, at ->
            exceedances += db to at
            true
        },
        onEvent = { finished += it },
        wallClock = { EPOCH_MS + fedFrames * 1000L / rate },
    )

    /** Подаёт синус 1 кГц заданной амплитуды (0 — цифровая тишина); время движется по числу кадров. */
    private fun feed(ms: Int, amplitude: Int) {
        val frames = (rate.toLong() * ms / 1000).toInt() // Long: 130 с × 48 кГц не влезает в Int
        val chunk = 1024
        val buffer = ShortArray(chunk)
        var phase = 0.0
        var fed = 0
        while (fed < frames) {
            val n = minOf(chunk, frames - fed)
            for (k in 0 until n) {
                buffer[k] = if (amplitude == 0) 0 else (amplitude * sin(phase)).toInt().toShort()
                phase += 2 * PI * 1000.0 / rate
            }
            fedFrames += n
            detector.process(buffer, n)
            fed += n
        }
    }

    private fun burst(amplitude: Int = 8000, ms: Int = 200) = feed(ms, amplitude)

    @Test
    fun silenceProducesNoEvents() {
        feed(3000, 0)
        assertTrue(exceedances.isEmpty())
        assertTrue(finished.isEmpty())
        assertTrue(levels.isNotEmpty() && levels.all { it == NoiseDetector.QUIET_DB })
    }

    @Test
    fun loudBurstOpensOneEventWithCorrectPeak() {
        feed(500, 0)
        burst()
        feed(3000, 0)

        assertEquals(1, exceedances.size)
        assertEquals(1, finished.size)
        // RMS синуса амплитуды 8000: (8000 / √2) / 32768 ≈ −15.3 dBFS
        val peak = finished[0].peakDb
        assertTrue("peak $peak", peak in -15.5f..-14.9f)
        assertTrue("duration ${finished[0].durationMs}", finished[0].durationMs in 1300L..1600L)
        assertTrue(finished[0].peakAt >= finished[0].startedAt)
    }

    @Test
    fun quietBurstBelowThresholdIsIgnored() {
        feed(500, 0)
        burst(amplitude = 300)
        feed(3000, 0)
        assertTrue(exceedances.isEmpty())
        assertTrue(finished.isEmpty())
    }

    @Test
    fun separatedBurstsProduceSeparateEvents() {
        feed(300, 0)
        burst()
        feed(2500, 0)
        burst()
        feed(3000, 0)
        assertEquals(2, exceedances.size)
        assertEquals(2, finished.size)
        assertTrue(finished[1].startedAt - finished[0].startedAt >= 2500L)
    }

    @Test
    fun continuousNoiseIsSplitIntoChunks() {
        feed(200, 0)
        feed(130_000, 8000)
        feed(3000, 0)
        // 130 с непрерывного шума не могут остаться одним событием: режем примерно по 60 с
        assertTrue("events ${finished.size}", finished.size >= 2)
        assertTrue(finished.all { it.durationMs <= NoiseDetector.MAX_EVENT_MS + 500 })
        assertEquals(finished.size + 0, exceedances.size)
    }

    @Test
    fun thresholdChangeAppliesImmediately() {
        detector.thresholdDb = -50f
        feed(300, 0)
        burst(amplitude = 300)
        feed(3000, 0)
        assertEquals(1, exceedances.size)
    }

    @Test
    fun displayedLevelHoldsThenDecays() {
        feed(300, 0)
        burst()
        feed(1000, 0)
        val peakIndex = levels.indexOfFirst { it > -20f }
        assertTrue(peakIndex >= 0)
        val rightAfter = levels[peakIndex + 2] // 100 мс после пика — ещё держится
        val oneSecondLater = levels[peakIndex + 2 + 20] // ещё 1 с тишины
        assertTrue(rightAfter > -20f)
        val drop = rightAfter - oneSecondLater
        assertTrue("drop $drop", drop in 15f..25f) // ≈20 дБ/с
    }

    @Test
    fun eventCarriesNotifiedFlag() {
        var notified = false
        detector = NoiseDetector(
            sampleRate = rate,
            thresholdDb = -35f,
            onLevel = {},
            onExceeded = { _, _ -> notified = true; true },
            onEvent = { finished += it },
            wallClock = { EPOCH_MS + fedFrames * 1000L / rate },
        )
        burst()
        feed(2000, 0)
        assertTrue(notified)
        assertTrue(finished.single().notified)
    }

    @Test
    fun eventsAreStampedWithWallClockTime() {
        // Регрессия: время события считалось от System.nanoTime(), то есть от загрузки устройства, —
        // push уходил с бессмысленным временем, а перемотка к пику в веб-архиве попадала мимо
        burst()
        feed(2000, 0)
        val event = finished.single()
        assertTrue("startedAt=${event.startedAt}", event.startedAt >= EPOCH_MS && event.startedAt < EPOCH_MS + 100)
        assertTrue("peakAt=${event.peakAt}", event.peakAt >= EPOCH_MS && event.peakAt < EPOCH_MS + 300)
    }

    private companion object {
        /** Произвольный момент календарного времени, с которого стартуют фиктивные часы. */
        const val EPOCH_MS = 1_767_656_000_000L
    }
}
