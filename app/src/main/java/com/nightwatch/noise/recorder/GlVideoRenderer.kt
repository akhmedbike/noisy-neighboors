package com.nightwatch.noise.recorder

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.EGLExt
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * GL-поток видеоконвейера: кадры камеры (OES-текстура SurfaceTexture) → поворот → таймкод →
 * входная поверхность видеоэнкодера. Работает на любой версии API (в отличие от CameraX OverlayEffect,
 * которому нужен API 29), потому что всё построено на EGL14 / GLES20.
 *
 * Ограничивает частоту кадров до 15: камера обычно отдаёт 30 fps, а лишние кадры пропускаются
 * до кодирования — энкодер за них не платит.
 *
 * @param width ширина выходного (закодированного) кадра
 * @param height высота выходного кадра
 * @param clockwiseDegrees на сколько градусов по часовой стрелке повернуть кадр сенсора
 * @param audioStartNanos System.nanoTime() в момент, от которого отсчитываются PTS звука: кадры видео
 *   помечаются на той же шкале, чтобы дорожки в файле шли синхронно
 */
class GlVideoRenderer(
    private val width: Int,
    private val height: Int,
    clockwiseDegrees: Int,
    private val audioStartNanos: Long,
    private val onError: (Throwable) -> Unit,
) {
    // В clip-space ось Y смотрит вверх, поэтому «по часовой на экране» — это отрицательный угол матрицы
    private val glRotationDegrees = -clockwiseDegrees.toFloat()

    private val thread = HandlerThread("NW-GlVideo").apply { start() }
    private val handler = Handler(thread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var outputSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderInputSurface: Surface? = null
    private var cameraTexture: SurfaceTexture? = null
    private var cameraSurface: Surface? = null
    private var cameraTextureId = 0
    private var cameraProgram: GlProgram? = null
    private var overlayProgram: GlProgram? = null
    private val overlay = TimestampOverlay()
    private val quadPositions = floatBuffer(FULL_RECT_COORDS)
    private val cameraTexCoords = floatBuffer(FULL_RECT_TEX_COORDS)
    // Bitmap через GLUtils.texImage2D приходит первой строкой в v=0, поэтому V для таймкода переворачиваем
    private val overlayTexCoords = floatBuffer(FULL_RECT_TEX_COORDS_FLIPPED_V)
    private val mvpMatrix = FloatArray(16)
    private val texMatrix = FloatArray(16)
    private val identityMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private var videoEncoder: VideoEncoder? = null

    @Volatile
    private var rendering = false
    private var nextFrameNanos = 0L

    init {
        runOnGl { initEgl() }
    }

    // ------------------------------------------------------------------ public API (потокобезопасный, блокирующий)

    /** Создаёт входную поверхность энкодера и делает её текущей для GL-контекста. */
    fun attachEncoder(encoder: VideoEncoder) {
        runOnGl {
            videoEncoder = encoder
            val inputSurface = encoder.createInputSurface()
            encoderInputSurface = inputSurface
            attachOutput(inputSurface)
        }
    }

    /** Использует экран как единственную цель, без энкодера. Surface принадлежит экрану. */
    fun attachPreview(surface: Surface) = runOnGl { attachOutput(surface) }

    private fun attachOutput(surface: Surface) {
        outputSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
        check(outputSurface != EGL14.EGL_NO_SURFACE) {
            "eglCreateWindowSurface failed: 0x${Integer.toHexString(EGL14.eglGetError())}"
        }
        check(EGL14.eglMakeCurrent(eglDisplay, outputSurface, outputSurface, eglContext)) {
            "eglMakeCurrent failed: 0x${Integer.toHexString(EGL14.eglGetError())}"
        }
        GLES20.glViewport(0, 0, width, height)

        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        cameraTextureId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        setTextureParams(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        cameraTexture = SurfaceTexture(false).also { it.attachToGLContext(cameraTextureId) }
        cameraProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER_EXTERNAL)
        overlayProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER_TEXTURE)
        overlay.initGl()
    }

    /** Поверхность, которую камера получает как цель захвата. */
    fun createCameraSurface(streamWidth: Int, streamHeight: Int): Surface {
        return runOnGl {
            val texture = checkNotNull(cameraTexture) { "Attach the encoder or preview output first" }
            texture.setDefaultBufferSize(streamWidth, streamHeight)
            Surface(texture).also { cameraSurface = it }
        }
    }

    fun beginRendering() {
        runOnGl {
            nextFrameNanos = 0L
            rendering = true
            cameraTexture?.setOnFrameAvailableListener({ onFrameAvailable() }, handler)
        }
    }

    /** Останавливает отрисовку и подаёт EOS в видеоэнкодер — после этого кадров больше не будет. */
    fun stopRendering() {
        try {
            runOnGl {
                rendering = false
                cameraTexture?.setOnFrameAvailableListener(null)
                handler.removeCallbacksAndMessages(null)
                videoEncoder?.signalEos()
            }
        } catch (t: Throwable) {
            // GL-поток не отвечает (камера/энкодер зависли) — EOS можно подать и отсюда, новых кадров всё равно нет
            Log.w(TAG, "GL thread unresponsive on stop, signalling EOS from caller thread", t)
            rendering = false
            videoEncoder?.signalEos()
        }
    }

    fun release() {
        try {
            runOnGl { releaseGl() }
        } catch (t: Throwable) {
            Log.w(TAG, "GL release failed", t)
        }
        thread.quitSafely()
    }

    // ------------------------------------------------------------------ GL thread

    private fun <T> runOnGl(block: () -> T): T {
        if (Looper.myLooper() == thread.looper) return block()
        val latch = CountDownLatch(1)
        var result: T? = null
        var error: Throwable? = null
        handler.post {
            try {
                result = block()
            } catch (t: Throwable) {
                error = t
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(GL_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw IllegalStateException("GL thread did not respond within ${GL_TIMEOUT_MS} ms")
        }
        error?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            "eglInitialize failed: 0x${Integer.toHexString(EGL14.eglGetError())}"
        }
        // Конфиг с EGL_RECORDABLE_ANDROID гарантирует, что поверхность примет MediaCodec; если драйвер
        // такого не выдаёт, берём обычный — программные и большинство аппаратных энкодеров его принимают
        eglConfig = chooseConfig()
        checkNotNull(eglConfig) { "No matching EGLConfig" }
        val attribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, attribs, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
    }

    /**
     * Перебирает наборы атрибутов от идеального к самому общему: списки конфигов у EGL-реализаций
     * разные (драйверы GPU, эмулятор), а нам годится любой с 8-битным цветом, умеющий OpenGL ES 2.
     */
    private fun chooseConfig(): EGLConfig? {
        val variants = listOf(
            "RGBA8+recordable" to attribs(rgba8 = true, recordable = true),
            "RGB8+recordable" to attribs(rgba8 = false, recordable = true),
            "RGBA8" to attribs(rgba8 = true, recordable = false),
            "RGB8" to attribs(rgba8 = false, recordable = false),
            "any ES2" to intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE),
            "first available" to intArrayOf(EGL14.EGL_NONE),
        )
        for ((label, attribs) in variants) {
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            // Порядок аргументов биндинга Android: за каждым массивом идёт его смещение, затем размер:
            // (dpy, attribs, attribsOffset, configs, configsOffset, configSize, numConfig, numConfigOffset).
            // Перепутать offsets/configSize нельзя: при configSize = 0 эмуляторный EGL всё равно пишет
            // найденные конфиги за границу массива и портит кучу процесса.
            val ok = EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, configs.size, count, 0)
            val config = configs[0]
            if (ok && count[0] > 0 && config != null) {
                Log.i(TAG, "EGL config selected: $label")
                return config
            }
            Log.w(TAG, "EGL config unavailable: $label (ok=$ok count=${count[0]} error=0x${Integer.toHexString(EGL14.eglGetError())})")
        }
        return null
    }

    private fun attribs(rgba8: Boolean, recordable: Boolean): IntArray {
        val list = mutableListOf(EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT)
        if (rgba8) {
            list += listOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
            )
        }
        if (recordable) list += listOf(EGL_RECORDABLE_ANDROID, 1)
        list += EGL14.EGL_NONE
        return list.toIntArray()
    }

    private fun onFrameAvailable() {
        if (!rendering) return
        val texture = cameraTexture ?: return
        try {
            texture.updateTexImage()
            val now = System.nanoTime()
            // Пропускаем кадр, если до следующего слота 15 fps ещё больше допуска (5 мс гасит джиттер камеры)
            if (nextFrameNanos != 0L && now < nextFrameNanos - FRAME_TOLERANCE_NS) return
            nextFrameNanos = if (nextFrameNanos == 0L) now + FRAME_INTERVAL_NS else max(nextFrameNanos + FRAME_INTERVAL_NS, now + 1)
            texture.getTransformMatrix(texMatrix)
            overlay.refresh(System.currentTimeMillis())
            drawFrame()
            // Без явной метки энкодер ставит кадру время swap — и видео отставало бы от звука на задержку
            // конвейера камеры. Берём момент срабатывания сенсора на шкале звука (обе шкалы — System.nanoTime())
            if (videoEncoder != null) {
                EGLExt.eglPresentationTimeANDROID(eglDisplay, outputSurface, (captureNanos(texture) - audioStartNanos).coerceAtLeast(0L))
            }
            if (!EGL14.eglSwapBuffers(eglDisplay, outputSurface)) {
                throw IllegalStateException("eglSwapBuffers failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
            }
        } catch (t: Throwable) {
            rendering = false
            onError(t)
        }
    }

    /** Момент срабатывания сенсора из буфера; если HAL пометил кадр чужой шкалой — текущее время. */
    private fun captureNanos(texture: SurfaceTexture): Long {
        val now = System.nanoTime()
        val sensor = texture.timestamp
        return if (sensor in (now - MAX_SENSOR_AGE_NS)..(now + MAX_SENSOR_AHEAD_NS)) sensor else now
    }

    private fun drawFrame() {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_BLEND)

        // 1. Кадр камеры с поворотом (сенсор обычно лежит «на боку» — ориентация 90° или 270°)
        val camera = cameraProgram ?: return
        camera.use()
        Matrix.setRotateM(mvpMatrix, 0, glRotationDegrees, 0f, 0f, 1f)
        GLES20.glUniformMatrix4fv(camera.mvpHandle, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(camera.texMatrixHandle, 1, false, texMatrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES20.glUniform1i(camera.textureHandle, 0)
        bindQuad(camera, quadPositions, cameraTexCoords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        // 2. Таймкод в левом верхнем углу, с альфа-смешением
        val stamp = overlayProgram ?: return
        stamp.use()
        overlayMatrix()
        GLES20.glUniformMatrix4fv(stamp.mvpHandle, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(stamp.texMatrixHandle, 1, false, identityMatrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlay.textureId)
        GLES20.glUniform1i(stamp.textureHandle, 0)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        bindQuad(stamp, quadPositions, overlayTexCoords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    /** Квад [-1..1]² масштабируется и сдвигается так, чтобы занять полосу в левом верхнем углу кадра. */
    private fun overlayMatrix() {
        val shortSide = minOf(width, height).toFloat()
        val targetWidth = shortSide * OVERLAY_WIDTH_FRACTION
        val scale = targetWidth / overlay.widthPx
        val clipW = targetWidth / width // доля ширины кадра; в clip-space полный экран равен 2 единицам
        val clipH = (overlay.heightPx * scale) / height
        val marginX = shortSide * OVERLAY_MARGIN_FRACTION * 2f / width
        val marginY = shortSide * OVERLAY_MARGIN_FRACTION * 2f / height
        Matrix.setIdentityM(mvpMatrix, 0)
        Matrix.translateM(mvpMatrix, 0, -1f + marginX + clipW, 1f - marginY - clipH, 0f)
        Matrix.scaleM(mvpMatrix, 0, clipW, clipH, 1f)
    }

    private fun releaseGl() {
        rendering = false
        runCatching { cameraTexture?.setOnFrameAvailableListener(null) }
        runCatching { cameraSurface?.release() }
        runCatching { cameraTexture?.release() }
        if (cameraTextureId != 0) GLES20.glDeleteTextures(1, intArrayOf(cameraTextureId), 0)
        runCatching { cameraProgram?.delete() }
        runCatching { overlayProgram?.delete() }
        runCatching { overlay.releaseGl() }
        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (outputSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, outputSurface)
        runCatching { encoderInputSurface?.release() }
        encoderInputSurface = null
        if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
        EGL14.eglReleaseThread()
        EGL14.eglTerminate(eglDisplay)
    }

    private companion object {
        const val TAG = "NightWatch/Gl"
        const val GL_TIMEOUT_MS = 10_000L
        const val TARGET_FPS = 15L
        const val FRAME_INTERVAL_NS = 1_000_000_000L / TARGET_FPS
        const val FRAME_TOLERANCE_NS = 5_000_000L
        const val OVERLAY_WIDTH_FRACTION = 0.62f
        const val OVERLAY_MARGIN_FRACTION = 0.035f
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val MAX_SENSOR_AGE_NS = 2_000_000_000L
        private const val MAX_SENSOR_AHEAD_NS = 500_000_000L
    }
}
