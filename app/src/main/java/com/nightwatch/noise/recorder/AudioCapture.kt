package com.nightwatch.noise.recorder

import com.nightwatch.noise.util.interfaceText
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import java.io.IOException

/**
 * Захват звука через AudioRecord.
 *
 * Порядок источников: UNPROCESSED (если устройство его честно поддерживает) → CAMCORDER → MIC.
 * UNPROCESSED нужен, чтобы системные AGC/шумодав не «съедали» глухие удары, топот и низкочастотный
 * гул — заодно его уровни можно интерпретировать как настоящие dBFS. На части прошивок UNPROCESSED
 * объявлен, но отдаёт цифровой ноль — такие источники отбрасываются проверкой сигнала.
 */
class AudioCapture private constructor(
    private val record: AudioRecord,
    val sourceName: String,
    private val onError: (Throwable) -> Unit,
) {
    val sampleRate: Int = record.sampleRate
    val unprocessed: Boolean = sourceName == SOURCE_UNPROCESSED
    internal var hasSignal: Boolean = false
        private set

    /** System.nanoTime() на момент начала отсчёта кадров — к нему привязаны PTS видео. */
    @Volatile
    var startNanos: Long = 0L
        private set

    private var thread: Thread? = null

    @Volatile
    private var running = false

    class UnavailableException(message: String) : IOException(message)

    /** Запускает поток чтения. onPcm получает (PCM16, число кадров, PTS первого кадра в мкс). */
    @SuppressLint("MissingPermission")
    fun startReading(onPcm: (ShortArray, Int, Long) -> Unit) {
        check(thread == null) { "AudioCapture already reading" }
        running = true
        startNanos = System.nanoTime()
        val r = record
        thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buffer = ShortArray(FRAMES_PER_READ)
            var frames = 0L
            try {
                while (running) {
                    val n = r.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                    if (n < 0) {
                        if (n == AudioRecord.ERROR_DEAD_OBJECT || n == AudioRecord.ERROR_INVALID_OPERATION) {
                            throw IOException("AudioRecord.read failed with $n")
                        }
                        continue
                    }
                    if (n == 0) continue
                    val ptsUs = frames * 1_000_000L / r.sampleRate
                    frames += n
                    onPcm(buffer, n, ptsUs)
                }
            } catch (t: Throwable) {
                if (running) onError(t)
            }
        }, "NW-AudioCapture").apply { start() }
    }

    fun stop() {
        running = false
        runCatching { record.stop() }
        thread?.let { t -> runCatching { t.join(2000) } }
        thread = null
        release()
    }

    private fun release() {
        runCatching { record.release() }
    }

    companion object {
        private const val TAG = "NightWatch/Audio"
        private const val FRAMES_PER_READ = 2048
        private const val SOURCE_UNPROCESSED = "UNPROCESSED"
        private val SAMPLE_RATES = intArrayOf(48_000, 44_100)

        fun candidateSources(context: Context): List<Pair<Int, String>> {
            val am = context.getSystemService(AudioManager::class.java)
            val supportsUnprocessed =
                am?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
            val result = ArrayList<Pair<Int, String>>(3)
            if (supportsUnprocessed) result += MediaRecorder.AudioSource.UNPROCESSED to SOURCE_UNPROCESSED
            result += MediaRecorder.AudioSource.CAMCORDER to "CAMCORDER"
            result += MediaRecorder.AudioSource.MIC to "MIC"
            return result
        }

        /** Подбирает рабочий источник и частоту. Бросает [UnavailableException], если микрофон не открылся вообще. */
        @SuppressLint("MissingPermission")
        fun open(context: Context, onError: (Throwable) -> Unit): AudioCapture {
            val sources = candidateSources(context)
            val failures = ArrayList<String>()
            var silentFallback: AudioCapture? = null
            for (rate in SAMPLE_RATES) {
                for ((source, name) in sources) {
                    val capture = try {
                        attempt(source, name, rate, onError)
                    } catch (e: UnavailableException) {
                        failures += e.message.orEmpty()
                        null
                    } ?: continue
                    if (capture.hasSignal) return capture
                    // Работает, но отдаёт цифровой ноль: оставляем как запасной вариант и пробуем следующий источник
                    if (silentFallback == null) silentFallback = capture else capture.stop()
                }
            }
            if (silentFallback != null) {
                Log.w(TAG, "Every audio source returns digital silence, using ${silentFallback.sourceName}")
                return silentFallback
            }
            throw UnavailableException(interfaceText("Could not open the microphone: ", "Не удалось открыть микрофон: ") + failures.joinToString("; "))
        }

        private fun attempt(source: Int, name: String, rate: Int, onError: (Throwable) -> Unit): AudioCapture {
            val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) throw UnavailableException("$name@$rate: getMinBufferSize=$minBuf")
            val record = try {
                AudioRecord(
                    source,
                    rate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf * 2, rate * 2),
                )
            } catch (e: IllegalArgumentException) {
                throw UnavailableException("$name@$rate: ${e.message}")
            }
            try {
                if (record.state != AudioRecord.STATE_INITIALIZED) throw UnavailableException(interfaceText("$name@$rate: initialization failed", "$name@$rate: не инициализировался"))
                record.startRecording()
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw UnavailableException(interfaceText("$name@$rate: could not start recording", "$name@$rate: не перешёл в состояние записи"))
                }
                val probe = ShortArray(1024)
                var hasSignal = false
                var attempts = 0
                while (attempts < 4 && !hasSignal) {
                    val n = record.read(probe, 0, probe.size, AudioRecord.READ_BLOCKING)
                    if (n <= 0) throw UnavailableException("$name@$rate: read=$n")
                    attempts++
                    for (i in 0 until n) {
                        if (probe[i] != 0.toShort()) {
                            hasSignal = true
                            break
                        }
                    }
                }
                return AudioCapture(record, name, onError).also { it.hasSignal = hasSignal }
            } catch (t: Throwable) {
                runCatching { record.release() }
                throw t
            }
        }
    }
}
