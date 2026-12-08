package com.nightwatch.noise.recorder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * PCM16 → AAC-LC через MediaCodec.
 *
 * Кодеком владеет ровно один поток ([thread]): в него приходят куски PCM, в нём читаются выходные
 * пакеты и в нём же кодек останавливается. Параллельные вызовы MediaCodec из разных потоков
 * (например, `release()` пока другой поток сидит в `dequeueOutputBuffer`) приводят к
 * use-after-free в нативном цикле кодека, поэтому все операции строго сериализованы.
 */
class AacEncoder(
    private val sampleRate: Int,
    private val channelCount: Int,
    private val bitRate: Int,
    private val sink: EncodedSink,
) {
    private val thread = HandlerThread("NW-AacEncoder").apply { start() }
    private val handler = Handler(thread.looper)
    private val bufferInfo = MediaCodec.BufferInfo()
    private val pendingChunks = AtomicInteger()
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
        configure(buildFormat(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    }

    @Volatile
    private var eosRequested = false
    private var eosQueued = false
    private var eosDelivered = false

    private fun buildFormat(): MediaFormat =
        MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount).apply {
            setString(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC.toString())
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_BYTES)
        }

    fun start() {
        handler.post {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            try {
                codec.start()
            } catch (t: Throwable) {
                sink.onEncoderError(Tracks.AUDIO, t)
            }
        }
    }

    /**
     * Принимает кусок PCM из потока захвата. Буфер вызывающего переиспользуется, поэтому данные
     * копируются. Если кодек не успевает и перед ним уже ждёт [MAX_PENDING_CHUNKS] кусков — лишнее отбрасывается.
     */
    fun feedPcm(samples: ShortArray, count: Int, ptsUs: Long) {
        if (eosRequested) return
        if (pendingChunks.incrementAndGet() > MAX_PENDING_CHUNKS) {
            pendingChunks.decrementAndGet()
            return
        }
        val bytes = ByteArray(count * 2 * channelCount)
        var i = 0
        while (i < bytes.size) {
            val sample = samples[i / 2]
            bytes[i] = sample.toByte()
            bytes[i + 1] = (sample.toInt() shr 8).toByte() // PCM16 little-endian, как ожидает энкодер
            i += 2
        }
        handler.post {
            try {
                encodePcm(bytes, ptsUs)
            } catch (t: Throwable) {
                sink.onEncoderError(Tracks.AUDIO, t)
            } finally {
                pendingChunks.decrementAndGet()
            }
        }
    }

    /** Конец потока: кодер додаёт хвост и отправляет в sink onEos. */
    fun signalEos() {
        eosRequested = true
        handler.post {
            try {
                val deadline = System.nanoTime() + EOS_WAIT_NANOS
                while (!eosDelivered && System.nanoTime() < deadline) {
                    if (!eosQueued) {
                        val index = codec.dequeueInputBuffer(0)
                        if (index >= 0) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosQueued = true
                        }
                    }
                    if (drainAvailable(10_000)) return@post
                }
                if (!eosDelivered) {
                    Log.w(TAG, "AAC encoder did not confirm EOS in time")
                    deliverEos()
                }
            } catch (t: Throwable) {
                sink.onEncoderError(Tracks.AUDIO, t)
            }
        }
    }

    /** Останавливает и освобождает кодек в его же потоке и дожидается этого (не дольше [RELEASE_TIMEOUT_MS]). */
    fun release() {
        val latch = CountDownLatch(1)
        handler.post {
            try {
                runCatching { codec.stop() }
                runCatching { codec.release() }
            } finally {
                latch.countDown()
            }
        }
        latch.await(RELEASE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        thread.quitSafely()
    }

    // ------------------------------------------------------------------ codec thread

    private fun encodePcm(bytes: ByteArray, ptsUs: Long) {
        var offset = 0
        var idleRounds = 0
        while (offset < bytes.size) {
            val index = codec.dequeueInputBuffer(0)
            if (index < 0) {
                // Входные буферы заняты — вычитываем готовые пакеты; если кодек так и не освободил место, кусок теряем
                drainAvailable(0)
                if (++idleRounds > DRAIN_ATTEMPTS) {
                    Log.w(TAG, "AAC encoder input stalled, dropping ${bytes.size - offset} bytes")
                    return
                }
                continue
            }
            idleRounds = 0
            val input = codec.getInputBuffer(index)
            if (input == null) {
                codec.queueInputBuffer(index, 0, 0, ptsUs, 0)
                return
            }
            input.clear()
            val bytesToWrite = minOf(input.remaining(), bytes.size - offset)
            input.put(bytes, offset, bytesToWrite)
            val offsetFrames = offset / (2 * channelCount)
            val chunkPts = ptsUs + offsetFrames * 1_000_000L / sampleRate
            codec.queueInputBuffer(index, 0, bytesToWrite, chunkPts, 0)
            offset += bytesToWrite
        }
        // Кадр AAC (1024 отсчёта) кодируется за доли миллисекунды — короткого ожидания хватает, чтобы забрать его сразу
        drainAvailable(FINAL_DRAIN_TIMEOUT_US)
    }

    /**
     * Вычитывает все готовые выходные пакеты.
     * @return true, если встретился EOS.
     */
    private fun drainAvailable(firstTimeoutUs: Long): Boolean {
        var timeout = firstTimeoutUs
        while (true) {
            val index = codec.dequeueOutputBuffer(bufferInfo, timeout)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return false
            if (handleOutput(index)) {
                deliverEos()
                return true
            }
            timeout = 0
        }
    }

    /** @return true, если в буфере был флаг конца потока. */
    private fun handleOutput(index: Int): Boolean {
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            sink.onFormat(Tracks.AUDIO, codec.outputFormat)
            return false
        }
        if (index < 0) return false
        try {
            val isConfig = bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            if (!isConfig && bufferInfo.size > 0) {
                val data = ByteArray(bufferInfo.size)
                codec.getOutputBuffer(index)?.apply {
                    position(bufferInfo.offset)
                    limit(bufferInfo.offset + bufferInfo.size)
                    get(data)
                }
                sink.onPacket(EncodedPacket(Tracks.AUDIO, data, bufferInfo.presentationTimeUs, false))
            }
            return bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        } finally {
            codec.releaseOutputBuffer(index, false)
        }
    }

    private fun deliverEos() {
        if (eosDelivered) return
        eosDelivered = true
        sink.onEos(Tracks.AUDIO)
    }

    private companion object {
        const val TAG = "NightWatch/Aac"
        const val MAX_INPUT_BYTES = 16_384
        const val MAX_PENDING_CHUNKS = 12
        const val DRAIN_ATTEMPTS = 20
        const val FINAL_DRAIN_TIMEOUT_US = 5_000L
        const val EOS_WAIT_NANOS = 3_000_000_000L
        const val RELEASE_TIMEOUT_MS = 2_000L
    }
}
