package com.nightwatch.noise.recorder

import com.nightwatch.noise.util.interfaceText
import android.content.Context
import android.media.MediaFormat
import android.util.Log
import com.nightwatch.noise.core.RecordMode
import com.nightwatch.noise.core.RecorderHub
import com.nightwatch.noise.core.RecordingKind
import com.nightwatch.noise.core.Settings
import com.nightwatch.noise.storage.CircularStorageManager
import java.util.concurrent.Executor

/**
 * Один сеанс записи. Собирает конвейер:
 *
 * ```
 * AudioRecord (UNPROCESSED → AAC 128 кбит/с, 48 кГц) ─┬─ NoiseDetector (RMS dBFS)
 *                                                      └─→ SegmentMuxer ─→ REC_….mp4 | m4a
 * Camera2 ─→ GlVideoRenderer (поворот + таймкод) ─→ H.264 720p 15 fps ─→ SegmentMuxer
 * ```
 *
 * Все операции start/stop вызываются с одного потока-исполнителя службы; колбэки рабочих потоков
 * приходят через [onFault]. Экземпляр одноразовый: после [stop] создаётся новый.
 */
class RecordEngine(
    private val context: Context,
    private val settings: Settings,
    private val storage: CircularStorageManager,
    private val hub: RecorderHub,
    private val io: Executor,
    /** Длина сегмента; отдельным параметром, чтобы debug-сборка могла проверять ротацию на коротких файлах. */
    private val segmentDurationMs: Long = settings.segmentMinutes * 60_000L,
    /** Пик превысил порог. Возвращает true, если push поставлен в очередь. Вызывается из аудиопотока. */
    private val onNoise: (levelDb: Float, timeMs: Long, fileName: String?) -> Boolean,
    private val onSegmentStarted: (fileName: String, startedAt: Long) -> Unit,
    private val onSegmentFinished: (fileName: String, durationMs: Long) -> Unit,
    private val onFault: (Throwable) -> Unit,
    /** false — принудительно только звук (служба включает после серии ошибок видео). */
    private val allowVideo: Boolean = true,
    /** Номер запасного размера потока: 0 — целевой 720p, дальше — меньшие, если HAL отверг предыдущий. */
    private val videoSizeAttempt: Int = 0,
) : EncodedSink {

    private var muxer: SegmentMuxer? = null
    private var aacEncoder: AacEncoder? = null
    private var capture: AudioCapture? = null

    @Volatile
    private var detector: NoiseDetector? = null
    private var videoEncoder: VideoEncoder? = null
    private var gl: GlVideoRenderer? = null
    private var camera: CameraSource? = null

    /** Файл, который писался, когда открылось текущее событие шума (сегмент может смениться раньше, чем событие закроется). */
    private var eventFile: String? = null

    @Volatile
    private var stopped = false

    @Volatile
    var activeKind: RecordingKind = RecordingKind.AUDIO
        private set

    // ------------------------------------------------------------------ lifecycle

    fun start() {
        check(muxer == null) { "Engine is already started" }
        stopped = false
        var kind = RecordingKind.AUDIO
        var plan: CameraPlan? = null
        if (settings.recordMode == RecordMode.VIDEO_AUDIO) {
            if (!allowVideo) {
                Log.w(TAG, "Video disabled, recording audio only")
            } else {
                try {
                    plan = CameraPlanner.plan(context, settings.cameraFacing, settings.videoRotation).atSize(videoSizeAttempt)
                    kind = RecordingKind.VIDEO
                } catch (e: Exception) {
                    Log.w(TAG, "Video unavailable, recording audio only", e)
                    hub.lastError.value = interfaceText("Camera unavailable. Recording audio only (${e.message}).", "Камера недоступна — ведётся только звук (${e.message})")
                }
            }
        }
        activeKind = kind

        val m = SegmentMuxer(
            storage = storage,
            kind = kind,
            segmentDurationMs = segmentDurationMs,
            onSegmentStarted = ::handleSegmentStarted,
            onSegmentFinished = ::handleSegmentFinished,
            requestVideoKeyFrame = { videoEncoder?.requestKeyFrame() },
            onVideoStalled = {
                fault(VideoStallException(interfaceText("No camera or encoder frames for ${SegmentMuxer.VIDEO_GRACE_MS / 1000} s", "Камера или энкодер не выдали ни одного кадра за ${SegmentMuxer.VIDEO_GRACE_MS / 1000} с")))
            },
        )
        muxer = m
        m.start()
        try {
            startAudio()
            plan?.let { startVideo(it) }
        } catch (t: Throwable) {
            // Сборка не удалась — аккуратно гасим то, что успело подняться, и пробрасываем ошибку службе
            stopped = true
            m.abort()
            release()
            throw t
        }
    }

    /**
     * Плавная остановка: EOS энкодерам → дожидаемся финализации файла → освобождаем ресурсы.
     * @param interrupted остановка вызвана сбоем, а не командой: сегмент без видео-кадров тогда не сохраняется
     */
    fun stop(timeoutMs: Long = STOP_TIMEOUT_MS, interrupted: Boolean = false) {
        stopped = true
        val m = muxer ?: return
        if (interrupted) m.markInterrupted()
        try {
            camera?.stop()
            gl?.stopRendering() // → EOS видео
            capture?.stop() // дожидается поток чтения
            aacEncoder?.signalEos() // → EOS звука
            if (!m.awaitFinished(timeoutMs)) {
                Log.w(TAG, "Muxer did not finalize in time, aborting the segment")
                m.abort()
                m.awaitFinished(ABORT_TIMEOUT_MS)
            }
            m.failure?.let { Log.w(TAG, "Muxer reported a failure", it) }
        } finally {
            release()
        }
    }

    /** Аварийное освобождение: писатель завершает файл тем, что есть, а мы дожидаемся этого. */
    fun releaseQuietly() {
        stopped = true
        val m = muxer
        m?.abort()
        // Не выходим, пока файл не закрыт: иначе он ещё пишется, когда следующий движок уже стартует
        m?.awaitFinished(ABORT_TIMEOUT_MS)
        release()
    }

    /**
     * Освобождает всё, что успело подняться. Порядок важен: сначала гаснут источники данных
     * (камера, микрофон, GL), и только потом энкодеры — чтобы в кодек никто не писал во время остановки.
     */
    private fun release() {
        camera?.stop()
        camera = null
        capture?.stop()
        capture = null
        gl?.release()
        gl = null
        aacEncoder?.release()
        aacEncoder = null
        videoEncoder?.release()
        videoEncoder = null
        detector?.reset()
        detector = null
        muxer = null
        hub.noiseDb.value = null
        hub.audioSource.value = null
        hub.videoInfo.value = null
    }

    private fun fault(t: Throwable) {
        if (stopped) return
        Log.e(TAG, "Engine fault", t)
        onFault(t)
    }

    // ------------------------------------------------------------------ audio

    private fun startAudio() {
        val audio = AudioCapture.open(context, ::fault)
        capture = audio
        hub.audioSource.value = audio.sourceName

        val aac = AacEncoder(audio.sampleRate, CHANNELS, AUDIO_BITRATE, this)
        aac.start()
        aacEncoder = aac

        val noise = NoiseDetector(
            sampleRate = audio.sampleRate,
            thresholdDb = settings.noiseThresholdDb.toFloat(),
            onLevel = { db -> hub.noiseDb.value = db },
            onExceeded = { db, at ->
                val file = hub.currentFile.value
                eventFile = file
                onNoise(db, at, file)
            },
            onEvent = { event ->
                val full = event.copy(fileName = eventFile.orEmpty())
                hub.lastNoiseEvent.value = full
                io.execute { storage.addNoiseEvent(full) }
            },
        )
        detector = noise

        audio.startReading { pcm, count, ptsUs ->
            noise.process(pcm, count)
            aac.feedPcm(pcm, count, ptsUs)
        }
    }

    // ------------------------------------------------------------------ video

    private fun startVideo(plan: CameraPlan) {
        val encoder = VideoEncoder(plan.outputWidth, plan.outputHeight, VIDEO_BITRATE, VIDEO_FPS, this)
        videoEncoder = encoder
        // Кадры видео помечаются временем на шкале звука — иначе дорожки в файле разъедутся на аптайм устройства
        val audioStartNanos = capture?.startNanos ?: System.nanoTime()
        val renderer = GlVideoRenderer(plan.outputWidth, plan.outputHeight, plan.clockwiseDegrees, audioStartNanos, ::fault)
        gl = renderer
        renderer.attachEncoder(encoder)
        encoder.start()
        val surface = renderer.createCameraSurface(plan.streamWidth, plan.streamHeight)
        val source = CameraSource(context, plan, ::fault)
        camera = source
        source.start(surface)
        renderer.beginRendering()
        hub.videoInfo.value = "${plan.outputWidth}×${plan.outputHeight} · $VIDEO_FPS fps · ${plan.streamWidth}×${plan.streamHeight}"
        if (plan.sizeIndex > 0) {
            hub.lastError.value = interfaceText("Camera is recording at ${plan.streamWidth}×${plan.streamHeight} after the preferred size failed", "Камера не открыла предпочтительный размер — видео пишется в ${plan.streamWidth}×${plan.streamHeight}")
        }
    }

    // ------------------------------------------------------------------ EncodedSink: энкодеры → муксер

    override fun onFormat(track: Int, format: MediaFormat) {
        muxer?.onFormat(track, format)
    }

    override fun onPacket(packet: EncodedPacket) {
        muxer?.onPacket(packet)
    }

    override fun onEos(track: Int) {
        muxer?.onEos(track)
    }

    override fun onEncoderError(track: Int, error: Throwable) {
        muxer?.onEncoderError(track, error)
        fault(error)
    }

    // ------------------------------------------------------------------ callbacks потока муксера

    private fun handleSegmentStarted(fileName: String, startedAt: Long) {
        hub.currentFile.value = fileName
        hub.segmentStartedAt.value = startedAt
        storage.enforceLimit(settings.storageLimit)
        hub.storage.value = storage.usage(settings.storageLimit)
        onSegmentStarted(fileName, startedAt)
    }

    private fun handleSegmentFinished(fileName: String, durationMs: Long) {
        hub.storage.value = storage.usage(settings.storageLimit)
        onSegmentFinished(fileName, durationMs)
    }

    private companion object {
        const val TAG = "NightWatch/Engine"
        const val CHANNELS = 1
        const val AUDIO_BITRATE = 128_000
        const val VIDEO_BITRATE = 1_200_000
        const val VIDEO_FPS = 15
        const val STOP_TIMEOUT_MS = 8_000L
        const val ABORT_TIMEOUT_MS = 3_000L
    }
}
