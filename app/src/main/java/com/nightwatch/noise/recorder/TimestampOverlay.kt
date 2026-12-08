package com.nightwatch.noise.recorder

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.opengl.GLES11
import android.opengl.GLES20
import android.opengl.GLUtils
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Вшитый таймкод: строка `yyyy-MM-dd HH:mm:ss` рисуется Canvas'ом в Bitmap и заливается в GL-текстуру
 * раз в секунду (когда меняется текст), после чего накладывается поверх кадра в левый верхний угол.
 */
class TimestampOverlay {
    private val sample = "2000-12-31 23:59:59"
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TEXT_SIZE_PX
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val stroke = Paint(fill).apply {
        style = Paint.Style.STROKE
        strokeWidth = STROKE_WIDTH_PX
        color = Color.BLACK
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val metrics = fill.fontMetrics
    private val padding = STROKE_WIDTH_PX.toInt() + 4
    private val bitmap: Bitmap = Bitmap.createBitmap(
        (fill.measureText(sample) + padding * 2).toInt(),
        (metrics.descent - metrics.ascent + padding * 2).toInt(),
        Bitmap.Config.ARGB_8888,
    )
    private val canvas = Canvas(bitmap)
    private val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    private var lastText: String? = null

    var textureId: Int = 0
        private set

    val widthPx: Int get() = bitmap.width
    val heightPx: Int get() = bitmap.height

    /** Вызывается на GL-потоке при созданном контексте. */
    fun initGl() {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        textureId = ids[0]
        GLES20.glBindTexture(GLES11.GL_TEXTURE_2D, textureId)
        setTextureParams(GLES11.GL_TEXTURE_2D)
        GLUtils.texImage2D(GLES11.GL_TEXTURE_2D, 0, GLES11.GL_RGBA, bitmap, 0)
    }

    /** Вызывается на GL-потоке перед отрисовкой каждого кадра. */
    fun refresh(nowMs: Long) {
        val text = formatter.format(Date(nowMs))
        if (text == lastText) return
        lastText = text
        bitmap.eraseColor(Color.TRANSPARENT)
        val baseline = padding - metrics.ascent
        canvas.drawText(text, padding.toFloat(), baseline, stroke)
        canvas.drawText(text, padding.toFloat(), baseline, fill)
        GLES20.glBindTexture(GLES11.GL_TEXTURE_2D, textureId)
        GLUtils.texImage2D(GLES11.GL_TEXTURE_2D, 0, GLES11.GL_RGBA, bitmap, 0)
    }

    fun releaseGl() {
        if (textureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
            textureId = 0
        }
        bitmap.recycle()
    }

    private companion object {
        // Текстура рисуется в 2× разрешении целевого размера и минифицируется с линейной фильтрацией — так мелкий текст остаётся читаемым
        const val TEXT_SIZE_PX = 64f
        const val STROKE_WIDTH_PX = 9f
    }
}
