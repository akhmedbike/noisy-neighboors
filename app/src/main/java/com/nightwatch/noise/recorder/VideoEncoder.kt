package com.nightwatch.noise.recorder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * H.264-энкодер с Surface-входом: кадры рисует в его входную поверхность GL-поток [GlVideoRenderer].
 *
 * Как и [AacEncoder], кодеком владеет один поток: чтение выходных пакетов, запрос ключевого кадра,
 * сигнал конца потока и освобождение выполняются в нём и никогда не пересекаются.
 * Цикл чтения сделан шагами (`drainStep`), чтобы между шагами поток успевал обрабатывать команды.
 */
class VideoEncoder(
    private val width: Int,
    private val height: Int,
    private val bitRate: Int,
    private val frameRate: Int,
    private val sink: EncodedSink,
) {
    private val thread = HandlerThread("NW-VideoEncoder").apply { start() }
    private val handler = Handler(thread.looper)
    private val bufferInfo = MediaCodec.BufferInfo()
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
        configure(buildFormat(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    }

    @Volatile
    private var released = false
    private var eosDelivered = false

    private fun buildFormat(): MediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            // Короткий GOP: новый сегмент начинается с ближайшего ключевого кадра, перемотка в браузере — мгновенная
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SEC)
            if (supportsConstantBitrate()) {
                // CBR держит расход места предсказуемым: VBR на детальной сцене легко уходит в полтора-два
                // раза выше цели. Есть не у всех энкодеров, поэтому перед использованием проверяем
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            }
        }

    private fun supportsConstantBitrate(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val probe = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            val name = list.findEncoderForFormat(probe) ?: return false
            // findEncoderForFormat возвращает имя, под которым кодек создаётся, а MediaCodecInfo может
            // представлять его под другим именем — сверяем и с каноническим
            val info = list.codecInfos.firstOrNull {
                it.isEncoder && (it.name == name || it.canonicalName == name)
            } ?: run {
                Log.w(TAG, "Encoder $name not found in codec list, bitrate mode left at default")
                return false
            }
            val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val encoderCaps = caps.encoderCapabilities
            val modes = listOf(
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR to "CBR",
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR to "VBR",
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ to "CQ",
            ).filter { encoderCaps.isBitrateModeSupported(it.first) }
            // С Android 12 энкодеры в режиме VBR придерживаются принудительного минимума качества и могут
            // писать с большим битрейтом, чем задано; на CBR это не распространяется
            Log.i(
                TAG,
                "Encoder ${info.name} supports ${modes.joinToString { it.second }} for ${width}x$height; " +
                    "target $bitRate bit/s, range ${caps.videoCapabilities?.bitrateRange}",
            )
            modes.any { it.first == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR }
        }.getOrDefault(false)
    }

    /** Вызывается на GL-потоке до [start] — в этот момент кодеком больше никто не пользуется. */
    fun createInputSurface(): Surface = codec.createInputSurface()

    fun start() {
        handler.post {
            try {
                codec.start()
                drainStep()
            } catch (t: Throwable) {
                fail(t)
            }
        }
    }

    fun requestKeyFrame() {
        handler.post {
            try {
                codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            } catch (t: Throwable) {
                Log.w(TAG, "Key frame request failed: $t")
            }
        }
    }

    /** Конец потока: после этого кадров в поверхность больше не рисуют. */
    fun signalEos() {
        handler.post {
            try {
                codec.signalEndOfInputStream()
            } catch (t: Throwable) {
                Log.w(TAG, "Video EOS failed: $t")
            }
        }
    }

    fun release() {
        if (released) return
        released = true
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

    private fun drainStep() {
        if (released) return
        val index = try {
            codec.dequeueOutputBuffer(bufferInfo, DRAIN_TIMEOUT_US)
        } catch (t: Throwable) {
            fail(t)
            return
        }
        if (handleOutput(index)) {
            if (!eosDelivered) {
                eosDelivered = true
                sink.onEos(Tracks.VIDEO)
            }
            return
        }
        handler.post(this::drainStep)
    }

    /** @return true, если в буфере был флаг конца потока. */
    private fun handleOutput(index: Int): Boolean {
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            sink.onFormat(Tracks.VIDEO, codec.outputFormat)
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
                val keyFrame = bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                sink.onPacket(EncodedPacket(Tracks.VIDEO, data, bufferInfo.presentationTimeUs, keyFrame))
            }
            return bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        } finally {
            codec.releaseOutputBuffer(index, false)
        }
    }

    private fun fail(t: Throwable) {
        if (!released) sink.onEncoderError(Tracks.VIDEO, t)
    }

    private companion object {
        const val TAG = "NightWatch/Video"
        const val I_FRAME_INTERVAL_SEC = 1
        const val DRAIN_TIMEOUT_US = 4_000L
        const val RELEASE_TIMEOUT_MS = 2_000L
    }
}
