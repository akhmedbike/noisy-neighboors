package com.nightwatch.noise.recorder

import com.nightwatch.noise.core.NoiseEventRecord
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Детектор пиков шума по RMS-уровню (dBFS) «сырого» PCM из AudioRecord.
 *
 * Звук режется на окна по 50 мс; для каждого окна считается RMS → dBFS.
 * Превышение порога открывает «событие», которое закрывается после [QUIET_TO_END_MS]
 * тишины ниже порога (с гистерезисом, чтобы дребезг уровня на границе не плодил события).
 * События, длина которых перевалила за [MAX_EVENT_MS], разрезаются — иначе бесконечный
 * гул превратился бы в одно никогда не заканчивающееся событие.
 */
class NoiseDetector(
    private val sampleRate: Int,
    @Volatile var thresholdDb: Float,
    private val onLevel: (Float) -> Unit,
    /** Один раз в начале каждого превышения. Возвращает true, если уведомление поставлено в очередь. */
    private val onExceeded: (levelDb: Float, startedAtMs: Long) -> Boolean,
    /** Когда всплеск закончился — с итоговым пиком и длительностью. */
    private val onEvent: (NoiseEventRecord) -> Unit,
    /**
     * Календарное время в мс. События попадают в индекс, в push и в перемотку веб-архива — везде
     * ожидается именно календарная шкала, поэтому монотонное System.nanoTime() здесь не годится:
     * на телефоне это дни с последней загрузки.
     */
    private val wallClock: () -> Long = System::currentTimeMillis,
) {
    private val windowSize = maxOf(1, sampleRate / 20)
    private val window = ShortArray(windowSize)
    private var filled = 0

    // Привязка «номер кадра → время»: якорь обновляется с каждым вызовом process, поэтому время
    // событий не плывёт на длинной записи и не отстаёт от календаря
    private var anchorFrames = 0L
    private var anchorWallMs = 0L
    private var consumedFrames = 0L

    private var previousDb = QUIET_DB
    private var displayDb = QUIET_DB
    private var active = false
    private var eventStartMs = 0L
    private var peakDb = QUIET_DB
    private var peakMs = 0L
    private var quietSinceMs = -1L
    private var notified = false

    val isEventActive: Boolean get() = active

    /** Вызывается из потока захвата звука. */
    fun process(samples: ShortArray, count: Int) {
        anchorFrames += count
        anchorWallMs = wallClock()
        var offset = 0
        while (offset < count) {
            val n = minOf(windowSize - filled, count - offset)
            System.arraycopy(samples, offset, window, filled, n)
            filled += n
            offset += n
            if (filled == windowSize) {
                consumedFrames += windowSize.toLong()
                val endMs = anchorWallMs - (anchorFrames - consumedFrames) * 1000L / sampleRate
                handleWindow(endMs)
                filled = 0
            }
        }
    }

    fun reset() {
        filled = 0
        active = false
        previousDb = QUIET_DB
        displayDb = QUIET_DB
    }

    private fun handleWindow(endMs: Long) {
        val startMs = endMs - windowSize * 1000L / sampleRate
        var sum = 0.0
        for (s in window) {
            val v = s.toDouble()
            sum += v * v
        }
        val rms = sqrt(sum / windowSize) / 32768.0
        val db = if (rms <= 1e-9) QUIET_DB else max(-90.0, 20.0 * log10(rms)).toFloat()

        // Отображаемый уровень: максимум за последние 100 мс со спадом 20 дБ/с — индикатор не мельтешит
        val smoothed = max(db, previousDb)
        displayDb = if (smoothed >= displayDb) smoothed else max(smoothed, displayDb - DECAY_DB_PER_WINDOW)
        previousDb = db
        onLevel(displayDb)

        if (!active) {
            if (db > thresholdDb) beginEvent(startMs, db)
            return
        }

        if (db > thresholdDb - HYSTERESIS_DB) {
            quietSinceMs = -1
            if (db > peakDb) {
                peakDb = db
                peakMs = startMs
            }
        } else if (quietSinceMs < 0) {
            quietSinceMs = startMs
        }

        val tooLong = endMs - eventStartMs > MAX_EVENT_MS
        val quietLong = quietSinceMs >= 0 && endMs - quietSinceMs >= QUIET_TO_END_MS
        if (!tooLong && !quietLong) return

        endEvent(endMs)
        if (tooLong && db > thresholdDb) beginEvent(startMs, db)
    }

    private fun beginEvent(startMs: Long, db: Float) {
        active = true
        eventStartMs = startMs
        peakDb = db
        peakMs = startMs
        quietSinceMs = -1
        notified = onExceeded(db, startMs)
    }

    private fun endEvent(endMs: Long) {
        active = false
        onEvent(
            NoiseEventRecord(
                fileName = "",
                startedAt = eventStartMs,
                peakAt = peakMs,
                peakDb = peakDb,
                durationMs = (endMs - eventStartMs).coerceAtLeast(0),
                notified = notified,
            ),
        )
    }

    companion object {
        const val HYSTERESIS_DB = 4f
        const val QUIET_TO_END_MS = 1200L
        const val MAX_EVENT_MS = 60_000L
        const val DECAY_DB_PER_WINDOW = 1f
        const val QUIET_DB = -90f
        /** Нижняя и верхняя границы слайдера порога. */
        const val THRESHOLD_MIN = -60
        const val THRESHOLD_MAX = -10
    }
}
