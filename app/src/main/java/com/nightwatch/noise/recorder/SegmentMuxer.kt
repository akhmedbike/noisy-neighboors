package com.nightwatch.noise.recorder

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import com.nightwatch.noise.core.RecordingKind
import com.nightwatch.noise.storage.CircularStorageManager
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Видео не отдало ни одного кадра за отведённое время — камера или энкодер зависли. */
class VideoStallException(message: String) : Exception(message)

/**
 * Муксер с сегментацией: складывает пакеты энкодеров в файлы `REC_…` заданной длины.
 *
 * Один поток-писатель владеет MediaMuxer — все решения о дорожках и ротации принимаются последовательно.
 * Переключение сегмента бесшовное: кодирование не прерывается, просто на очередном ключевом кадре
 * видео (или по таймеру в режиме «только звук») закрывается текущий файл и открывается следующий.
 * Звук при этом не теряется ни слева, ни справа от границы.
 *
 * Видеодорожка попадает в файл только вместе с первым кадром. Пока кадра нет, звук копится в памяти
 * (не дольше [VIDEO_GRACE_MS]); если камера так и не выдала кадр, файл пишется без видео, а движок
 * получает [onVideoStalled]. Благодаря этому в архиве не бывает файлов с пустой видео-дорожкой,
 * а звук не пропадает из-за того, что видео не завелось.
 *
 * Пакеты и управляющие сообщения идут через одну FIFO-очередь, поэтому порядок «формат → пакеты → EOS»
 * всегда сохраняется. Чтобы очередь не росла бесконечно при медленном диске, объём ждущих данных
 * ограничен семафором-бюджетом: видеоэнкодер при исчерпании ждёт, аудио — отбрасывает пакеты.
 */
class SegmentMuxer(
    private val storage: CircularStorageManager,
    private val kind: RecordingKind,
    private val segmentDurationMs: Long,
    private val onSegmentStarted: (fileName: String, startedAt: Long) -> Unit,
    private val onSegmentFinished: (fileName: String, durationMs: Long) -> Unit,
    /** Просит видеоэнкодер выдать ключевой кадр (для мгновенного старта нового сегмента). */
    private val requestVideoKeyFrame: () -> Unit,
    /** В сегменте «видео» не пришёл ни один кадр за [VIDEO_GRACE_MS]. Вызывается на потоке муксера. */
    private val onVideoStalled: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) : EncodedSink {

    private sealed interface Msg {
        class Format(val track: Int, val format: MediaFormat) : Msg
        class Packet(val track: Int, val data: ByteArray, val ptsUs: Long, val keyFrame: Boolean, val units: Int) : Msg
        class Eos(val track: Int) : Msg
        object Switch : Msg
        class VideoGrace(val segment: Int) : Msg
        object Abort : Msg
    }

    private val videoExpected = kind == RecordingKind.VIDEO
    private val queue = LinkedBlockingQueue<Msg>()
    private val budget = Semaphore(MAX_IN_FLIGHT_UNITS)

    private val formats = arrayOfNulls<MediaFormat>(2)
    private val trackIndex = IntArray(2) { -1 }
    private val firstPtsUs = LongArray(2) { -1L }
    private val lastPtsUs = LongArray(2) { -1L }
    private val frameUs = LongArray(2)
    private val eosSeen = BooleanArray(2)
    private val pending = ArrayList<Msg.Packet>()
    private val bufferInfo = MediaCodec.BufferInfo()

    private var muxer: MediaMuxer? = null
    private var currentFile: File? = null
    private var started = false
    private var videoInFile = false
    private var segment = 0
    private var nextSwitchAt = 0L
    private var switchPending = false
    private var switchRequestedAt = 0L
    private var stopRequested = false

    /** Сегмент закрыт аварией (сбой движка, abort), а не штатным EOS. */
    @Volatile
    private var interrupted = false

    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "NW-MuxerTimer").apply { isDaemon = true }
    }
    private var switchTimer: ScheduledFuture<*>? = null
    private val finishedLatch = CountDownLatch(1)
    private lateinit var thread: Thread

    /** Ошибка, сломавшая муксер (диск, энкодер); null, если всё прошло штатно. */
    @Volatile
    var failure: Throwable? = null
        private set

    /** Сколько аудиопакетов отброшено из-за переполнения (признак слишком медленной памяти). */
    @Volatile
    var droppedAudio: Long = 0L
        private set

    val isFinished: Boolean get() = finishedLatch.count == 0L

    fun start() {
        thread = Thread(::writerLoop, "NW-Muxer").apply { start() }
    }

    /** Ожидает финализации текущего файла после получения EOS от всех дорожек. */
    fun awaitFinished(timeoutMs: Long): Boolean = finishedLatch.await(timeoutMs, TimeUnit.MILLISECONDS)

    /** Принудительно завершает текущий файл тем, что уже записано. */
    fun abort() {
        queue.offer(Msg.Abort)
    }

    /** Текущий сегмент закрывается из-за сбоя, а не по воле пользователя. */
    fun markInterrupted() {
        interrupted = true
    }

    // ------------------------------------------------------------------ EncodedSink

    override fun onFormat(track: Int, format: MediaFormat) {
        queue.offer(Msg.Format(track, format))
    }

    override fun onPacket(packet: EncodedPacket) {
        val units = ((packet.data.size + BUDGET_UNIT_BYTES - 1) / BUDGET_UNIT_BYTES).toInt()
        if (packet.track == Tracks.VIDEO) {
            try {
                budget.acquire(units) // видео не теряем — энкодер подождёт, пока писатель освободит место
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        } else if (!budget.tryAcquire(units)) {
            droppedAudio++
            return
        }
        queue.offer(Msg.Packet(packet.track, packet.data, packet.presentationTimeUs, packet.keyFrame, units))
    }

    override fun onEos(track: Int) {
        queue.offer(Msg.Eos(track))
    }

    override fun onEncoderError(track: Int, error: Throwable) {
        Log.e(TAG, "Encoder track $track failed", error)
        failure = error
        queue.offer(Msg.Abort)
    }

    // ------------------------------------------------------------------ writer thread

    private fun writerLoop() {
        try {
            openSegment(clock())
            nextSwitchAt = clock() + segmentDurationMs
            scheduleSwitch(nextSwitchAt)
            while (true) {
                val msg = queue.take()
                if (!handle(msg)) break
            }
        } catch (t: Throwable) {
            failure = t
            interrupted = true
            Log.e(TAG, "Segment writer failed", t)
        } finally {
            stopRequested = true
            try {
                closeSegment()
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to close segment", t)
            }
            scheduler.shutdownNow()
            finishedLatch.countDown()
        }
    }

    /** @return false, когда цикл писателя должен завершиться. */
    private fun handle(msg: Msg): Boolean = when (msg) {
        is Msg.Format -> {
            formats[msg.track] = msg.format
            frameUs[msg.track] = nominalFrameUs(msg.track, msg.format)
            startMuxerIfReady()
            true
        }
        is Msg.Packet -> {
            try {
                write(msg)
            } finally {
                budget.release(msg.units)
            }
            true
        }
        is Msg.Eos -> {
            stopRequested = true
            eosSeen[msg.track] = true
            !(eosSeen[Tracks.AUDIO] && (!videoExpected || eosSeen[Tracks.VIDEO]))
        }
        Msg.Switch -> {
            onSwitchTimer()
            true
        }
        is Msg.VideoGrace -> {
            if (msg.segment == segment && !started && !stopRequested) startWithoutVideo()
            true
        }
        Msg.Abort -> {
            stopRequested = true
            interrupted = true
            false
        }
    }

    private fun openSegment(at: Long) {
        val (file, startedAt) = storage.createSegmentFile(at, kind)
        muxer = try {
            MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (t: Throwable) {
            storage.onSegmentAborted(file)
            throw t
        }
        currentFile = file
        segment++
        started = false
        videoInFile = false
        switchPending = false
        pending.clear()
        trackIndex.fill(-1)
        firstPtsUs.fill(-1L)
        lastPtsUs.fill(-1L)
        storage.onSegmentStarted(file, startedAt, kind)
        onSegmentStarted(file.name, startedAt)
        startMuxerIfReady()
        if (!started) scheduleVideoGrace()
    }

    /**
     * MediaMuxer стартует, когда известен формат звука. Видеодорожка добавляется не с объявлением
     * формата, а с первым кадром: объявление энкодер делает сразу, а кадр — только когда камера
     * действительно что-то отдала.
     */
    private fun startMuxerIfReady(withVideo: Boolean = videoExpected) {
        val m = muxer ?: return
        if (started) return
        val audio = formats[Tracks.AUDIO] ?: return
        val video = formats[Tracks.VIDEO]
        if (withVideo && (video == null || pending.none { it.track == Tracks.VIDEO })) return
        if (withVideo) trackIndex[Tracks.VIDEO] = m.addTrack(video!!)
        trackIndex[Tracks.AUDIO] = m.addTrack(audio)
        m.start()
        started = true
        videoInFile = withVideo
        val buffered = pending.toList()
        pending.clear()
        for (p in buffered) writePacket(p)
    }

    /** Снимок таймера: видео так и не пришло — пишем сегмент одним звуком и сообщаем движку. */
    private fun startWithoutVideo() {
        Log.w(TAG, "No video frame within ${VIDEO_GRACE_MS} ms, writing ${currentFile?.name} without a video track")
        startMuxerIfReady(withVideo = false)
        if (started) onVideoStalled()
    }

    private fun write(msg: Msg.Packet) {
        if (msg.track == Tracks.VIDEO && !videoExpected) return
        if (!started) {
            // Файл ещё не открыт для записи: его открывает ключевой кадр (первый пакет энкодера всегда ключевой)
            if (msg.track == Tracks.VIDEO && !msg.keyFrame) return
            if (pending.size >= MAX_PENDING_PACKETS) return
            pending.add(msg)
            if (msg.track == Tracks.VIDEO) startMuxerIfReady()
            return
        }
        if (msg.track == Tracks.VIDEO && !videoInFile) {
            // Сегмент уже пишется без видео (кадры опоздали к его началу): видео вернётся с нового сегмента
            if (msg.keyFrame) startNextSegmentWith(msg)
            return
        }
        if (msg.track == Tracks.VIDEO && switchPending &&
            (msg.keyFrame || clock() - switchRequestedAt >= KEY_FRAME_GRACE_MS)
        ) {
            startNextSegmentWith(msg)
            return
        }
        writePacket(msg)
    }

    private fun writePacket(msg: Msg.Packet) {
        val m = muxer ?: return
        val index = trackIndex[msg.track]
        if (index < 0) return
        // MediaMuxer требует монотонные PTS внутри дорожки; отдельные энкодеры с B-кадрами могут их переворачивать
        var pts = msg.ptsUs
        val last = lastPtsUs[msg.track]
        if (last >= 0 && pts <= last) pts = last + 1
        if (firstPtsUs[msg.track] < 0) firstPtsUs[msg.track] = pts
        lastPtsUs[msg.track] = pts
        bufferInfo.set(0, msg.data.size, pts, if (msg.track == Tracks.VIDEO && msg.keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        m.writeSampleData(index, ByteBuffer.wrap(msg.data), bufferInfo)
    }

    /** Закрывает текущий сегмент и открывает следующий, который начинается с [keyFrame]. */
    private fun startNextSegmentWith(keyFrame: Msg.Packet) {
        switchSegment()
        pending.add(keyFrame)
        startMuxerIfReady()
    }

    private fun scheduleSwitch(at: Long) {
        switchTimer?.cancel(false)
        val delay = (at - clock()).coerceAtLeast(MIN_SWITCH_DELAY_MS)
        switchTimer = scheduler.schedule({ queue.offer(Msg.Switch) }, delay, TimeUnit.MILLISECONDS)
    }

    private fun scheduleVideoGrace() {
        if (!videoExpected) return
        val opened = segment
        scheduler.schedule({ queue.offer(Msg.VideoGrace(opened)) }, VIDEO_GRACE_MS, TimeUnit.MILLISECONDS)
    }

    private fun onSwitchTimer() {
        val now = clock()
        if (stopRequested) return
        if (switchPending) {
            // Ключевой кадр так и не пришёл (камера замерла) — режем по таймауту, чтобы не уйти от расписания
            val left = KEY_FRAME_GRACE_MS - (now - switchRequestedAt)
            if (left <= 0) switchSegment() else scheduleSwitch(now + left)
            return
        }
        if (!started) {
            scheduleSwitch(now + 5_000) // форматы ещё не пришли — провернем позже, не открывая новый файл
            return
        }
        if (videoExpected && videoInFile) {
            switchPending = true
            switchRequestedAt = now
            requestVideoKeyFrame()
        } else {
            switchSegment()
        }
    }

    private fun switchSegment() {
        closeSegment()
        if (stopRequested) return
        openSegment(clock())
        nextSwitchAt += segmentDurationMs
        if (nextSwitchAt <= clock()) nextSwitchAt = clock() + segmentDurationMs
        scheduleSwitch(nextSwitchAt)
    }

    private fun closeSegment() {
        val m = muxer
        val file = currentFile
        muxer = null
        currentFile = null
        if (m == null || file == null) return
        var finalized = false
        try {
            if (started && firstPtsUs.any { it >= 0 }) {
                m.stop()
                finalized = true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to finalize ${file.name}", t)
        } finally {
            runCatching { m.release() }
        }
        started = false
        if (shouldKeepSegment(finalized, videoExpected, videoInFile, interrupted)) {
            val durationMs = segmentDurationMs(firstPtsUs, lastPtsUs, frameUs)
            storage.onSegmentFinished(file, durationMs)
            onSegmentFinished(file.name, durationMs)
        } else {
            Log.i(TAG, "Discarding segment ${file.name} (finalized=$finalized, video=$videoInFile, interrupted=$interrupted)")
            storage.onSegmentAborted(file)
        }
    }

    companion object {
        private const val TAG = "NightWatch/Muxer"
        const val BUDGET_UNIT_BYTES = 16 * 1024
        const val MAX_IN_FLIGHT_UNITS = 2048 // 32 МБ ждущих пакетов
        const val MAX_PENDING_PACKETS = 512
        const val KEY_FRAME_GRACE_MS = 4_000L

        /** Сколько сегмент «видео» ждёт первый кадр, прежде чем остаться без видеодорожки. */
        const val VIDEO_GRACE_MS = 8_000L
        private const val MIN_SWITCH_DELAY_MS = 1_000L
        private const val AAC_FRAME_SAMPLES = 1024L

        /**
         * Оставлять ли закрытый сегмент в архиве. Не завершённый муксером файл не воспроизвести.
         * Сегмент «видео» без единого кадра, оборванный аварией, — мусор от неудачного запуска камеры
         * (или её зависания); такой же, но остановленный штатно, храним: звук в нём — доказательство.
         */
        fun shouldKeepSegment(finalized: Boolean, videoExpected: Boolean, videoInFile: Boolean, interrupted: Boolean): Boolean =
            finalized && (videoInFile || !videoExpected || !interrupted)

        /** Длительность в мс от первого кадра до конца последнего — по всем дорожкам, где есть кадры. */
        fun segmentDurationMs(firstPtsUs: LongArray, lastPtsUs: LongArray, frameUs: LongArray): Long {
            var start = Long.MAX_VALUE
            var end = Long.MIN_VALUE
            for (track in firstPtsUs.indices) {
                if (firstPtsUs[track] < 0) continue
                start = minOf(start, firstPtsUs[track])
                end = maxOf(end, lastPtsUs[track] + frameUs[track])
            }
            if (start == Long.MAX_VALUE) return 0L
            return ((end - start + 500) / 1000).coerceAtLeast(0L)
        }

        /** Номинальная длительность одного кадра дорожки: её PTS задаёт начало, а не конец кадра. */
        fun nominalFrameUs(track: Int, format: MediaFormat): Long = when (track) {
            Tracks.AUDIO -> {
                val rate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
                if (rate > 0) AAC_FRAME_SAMPLES * 1_000_000L / rate else DEFAULT_AUDIO_FRAME_US
            }
            else -> {
                val fps = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) format.getInteger(MediaFormat.KEY_FRAME_RATE) else 0
                if (fps > 0) 1_000_000L / fps else DEFAULT_VIDEO_FRAME_US
            }
        }

        private const val DEFAULT_AUDIO_FRAME_US = 21_333L
        private const val DEFAULT_VIDEO_FRAME_US = 33_333L
    }
}
