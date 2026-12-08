package com.nightwatch.noise.recorder

import android.media.MediaFormat

/** Номера дорожек внутри конвейера. */
object Tracks {
    const val VIDEO = 0
    const val AUDIO = 1
}

class EncodedPacket(
    val track: Int,
    val data: ByteArray,
    val presentationTimeUs: Long,
    val keyFrame: Boolean,
)

/** Приёмник закодированных пакетов. Все методы вызываются из потока соответствующего энкодера. */
interface EncodedSink {
    fun onFormat(track: Int, format: MediaFormat)

    fun onPacket(packet: EncodedPacket)

    fun onEos(track: Int)

    fun onEncoderError(track: Int, error: Throwable)
}
