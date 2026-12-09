package com.nightwatch.noise.recorder

import com.nightwatch.noise.util.interfaceText
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import com.nightwatch.noise.core.CameraFacing
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.math.abs

open class CameraUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** HAL не принял набор потоков (обычно — не поддерживает запрошенный размер); повод попробовать размер поменьше. */
class CameraSessionException(message: String) : CameraUnavailableException(message)

/** Что и как снимаем: камера, размер потока, поворот кадра и диапазон FPS. */
data class CameraPlan(
    val cameraId: String,
    /** Размеры потока в порядке предпочтения: цель 720p, затем запасные на случай отказа HAL. */
    val sizes: List<Size>,
    val sizeIndex: Int = 0,
    /** На сколько градусов по часовой стрелке повернуть кадр сенсора, чтобы изображение было вертикальным. */
    val clockwiseDegrees: Int,
    val sensorOrientation: Int,
    val lensFacing: Int,
    val fpsRange: Range<Int>?,
) {
    val streamWidth: Int get() = sizes[sizeIndex].width
    val streamHeight: Int get() = sizes[sizeIndex].height
    val rotated: Boolean get() = clockwiseDegrees % 180 == 90

    /** Размер закодированного кадра (поток, повёрнутый на 90°/270°, меняет ширину и высоту местами). */
    val outputWidth: Int get() = if (rotated) streamHeight else streamWidth
    val outputHeight: Int get() = if (rotated) streamWidth else streamHeight

    fun atSize(attempt: Int): CameraPlan = copy(sizeIndex = attempt.coerceIn(0, sizes.lastIndex))
}

/** Синхронно (по статическим характеристикам камеры) решает, какую камеру и формат использовать. */
object CameraPlanner {
    @SuppressLint("MissingPermission")
    fun plan(context: Context, facing: CameraFacing, rotationOverride: Int?): CameraPlan {
        val manager = context.getSystemService(CameraManager::class.java)
            ?: throw CameraUnavailableException(interfaceText("CameraManager is unavailable", "CameraManager недоступен"))
        val ids = manager.cameraIdList
        if (ids.isEmpty()) throw CameraUnavailableException(interfaceText("No camera found", "Камеры не найдены"))

        val wanted =
            if (facing == CameraFacing.BACK) CameraCharacteristics.LENS_FACING_BACK else CameraCharacteristics.LENS_FACING_FRONT
        var cameraId = ids.firstOrNull { id ->
            runCatching { manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == wanted }
                .getOrDefault(false)
        }
        if (cameraId == null) {
            // Запрошенной камеры нет (например, фронтальной) — берём первую имеющуюся
            Log.w(TAG, "No camera with LENS_FACING=$wanted, falling back to ${ids[0]}")
            cameraId = ids[0]
        }

        val chars = manager.getCameraCharacteristics(cameraId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw CameraUnavailableException(interfaceText("Camera formats are unavailable", "Камера не сообщает поддерживаемые форматы"))
        val sizes = map.getOutputSizes(SurfaceTexture::class.java)
            ?: throw CameraUnavailableException(interfaceText("Camera has no SurfaceTexture output sizes", "Камера не отдаёт размеры для SurfaceTexture"))
        val size = chooseSize(sizes)
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val clockwise = ((rotationOverride ?: sensorOrientation) % 360 + 360) % 360
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        return CameraPlan(
            cameraId = cameraId,
            sizes = candidateSizes(sizes),
            clockwiseDegrees = clockwise,
            sensorOrientation = sensorOrientation,
            lensFacing = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK,
            fpsRange = ranges?.let { chooseFpsRange(it) },
        )
    }

    /** Цель — 1280×720; если такой размер не поддерживается, берём ближайший по площади (не выше 1080p). */
    fun chooseSize(sizes: Array<Size>): Size {
        sizes.firstOrNull { it.width == TARGET_WIDTH && it.height == TARGET_HEIGHT }?.let { return it }
        val targetArea = TARGET_WIDTH.toLong() * TARGET_HEIGHT
        return sizes
            .filter { it.width.toLong() * it.height <= MAX_AREA }
            .minByOrNull { abs(it.width.toLong() * it.height - targetArea) }
            ?: sizes.maxByOrNull { it.width.toLong() * it.height }
            ?: Size(TARGET_WIDTH, TARGET_HEIGHT)
    }

    /** Размеры в порядке предпочтения: цель 720p, затем маленькие запасные — если HAL отвергнет сессию. */
    fun candidateSizes(sizes: Array<Size>): List<Size> {
        val distinct = sizes.distinct()
        val fallbacks = listOf(Size(640, 480), Size(320, 240)).mapNotNull { want ->
            distinct.firstOrNull { it.width == want.width && it.height == want.height }
        }
        return (listOf(chooseSize(distinct.toTypedArray())) + fallbacks).distinct()
    }

    /** Предпочитаем фиксированные 15 fps; иначе — диапазон с нижней границей поближе к 15 и наименьшей верхней. */
    fun chooseFpsRange(ranges: Array<Range<Int>>): Range<Int> {
        ranges.firstOrNull { it.lower == TARGET_FPS && it.upper == TARGET_FPS }?.let { return it }
        return ranges
            .filter { it.upper >= TARGET_FPS && it.lower <= TARGET_FPS }
            .sortedWith(compareBy<Range<Int>> { TARGET_FPS - it.lower }.thenBy { it.upper })
            .firstOrNull()
            ?: ranges.maxByOrNull { it.upper }
            ?: Range(TARGET_FPS, TARGET_FPS)
    }

    private const val TAG = "NightWatch/Camera"
    const val TARGET_WIDTH = 1280
    const val TARGET_HEIGHT = 720
    const val TARGET_FPS = 15
    private const val MAX_AREA = 1920L * 1080
}

/** Одна capture-сессия Camera2: повторяющийся запрос RECORD в поверхность GL-рендерера. */
@SuppressLint("MissingPermission")
class CameraSource(
    private val context: Context,
    private val plan: CameraPlan,
    private val onError: (Throwable) -> Unit,
) {
    private val thread = HandlerThread("NW-Camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { runnable -> handler.post(runnable) }
    private var targetSurface: Surface? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null

    @Volatile
    private var closed = false
    private var opening = false
    private val openSettled = CountDownLatch(1)
    private var consecutiveFailures = 0
    private var configuredNanos = 0L
    private var lastFrameNanos = 0L

    @Synchronized
    fun start(surface: Surface) {
        targetSurface = surface
        try {
            val manager = context.getSystemService(CameraManager::class.java)
                ?: throw CameraUnavailableException(interfaceText("CameraManager is unavailable", "CameraManager недоступен"))
            opening = true
            manager.openCamera(plan.cameraId, stateCallback, handler)
        } catch (t: Throwable) {
            opening = false
            openSettled.countDown()
            fail(t)
        }
    }

    fun stop() {
        val pending = synchronized(this) {
            closed = true
            if (!opening) {
                handler.removeCallbacksAndMessages(null)
                runCatching { session?.stopRepeating() }
                runCatching { session?.close() }
                runCatching { device?.close() }
                thread.quitSafely()
            }
            opening
        }
        // Если превью закрыли сразу после открытия, callback должен успеть вернуть камеру системе.
        if (pending) openSettled.await(2, TimeUnit.SECONDS)
    }

    private fun fail(t: Throwable) {
        if (closed) return
        Log.e(TAG, "Camera ${plan.cameraId} failed", t)
        closed = true
        onError(t)
    }

    private val stateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            synchronized(this@CameraSource) {
                opening = false
                if (closed) {
                    camera.close()
                    thread.quitSafely()
                } else {
                    device = camera
                    createSession(camera)
                }
                openSettled.countDown()
            }
        }

        override fun onDisconnected(camera: CameraDevice) {
            handleDeviceFailure(camera, CameraUnavailableException(interfaceText("The device disconnected the camera", "Камера отключилась системами устройства")))
        }

        override fun onError(camera: CameraDevice, error: Int) {
            handleDeviceFailure(camera, CameraUnavailableException(interfaceText("Camera error (code $error)", "Ошибка камеры (код $error)")))
        }
    }

    @Synchronized
    private fun handleDeviceFailure(camera: CameraDevice, error: Throwable) {
        opening = false
        camera.close()
        if (closed) thread.quitSafely() else fail(error)
        openSettled.countDown()
    }

    private fun createSession(camera: CameraDevice) {
        val surface = targetSurface ?: return
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                // Первый аргумент — тип сессии (regular / high-speed), а не TEMPLATE_*: шаблон запроса
                // задаётся позже, в createCaptureRequest
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(surface)),
                    executor,
                    sessionCallback,
                )
                camera.createCaptureSession(config)
            } else {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(listOf(surface), sessionCallback, handler)
            }
        } catch (t: Throwable) {
            fail(t)
        }
    }

    private val sessionCallback = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(s: CameraCaptureSession) {
            if (closed) {
                s.close()
                return
            }
            session = s
            try {
                val owner = device ?: throw CameraUnavailableException(interfaceText("Camera closed before session setup", "Камера закрылась до конфигурации сессии"))
                val target = targetSurface ?: throw CameraUnavailableException(interfaceText("Camera surface has been released", "Поверхность камеры уже освобождена"))
                val request = owner.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                    addTarget(target)
                    plan.fpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                }
                s.setRepeatingRequest(request.build(), captureCallback, handler)
                consecutiveFailures = 0
                configuredNanos = System.nanoTime()
                lastFrameNanos = 0L
                handler.postDelayed(::checkCameraAlive, WATCHDOG_INTERVAL_MS)
            } catch (t: Throwable) {
                fail(t)
            }
        }

        override fun onConfigureFailed(s: CameraCaptureSession) {
            s.close()
            fail(CameraSessionException(interfaceText("Could not configure a ${plan.streamWidth}×${plan.streamHeight} capture session", "Камера не смогла открыть сессию записи ${plan.streamWidth}×${plan.streamHeight}")))
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: android.hardware.camera2.TotalCaptureResult,
        ) {
            consecutiveFailures = 0
            lastFrameNanos = System.nanoTime()
        }

        override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
            // Единичные сбои нормальны; длинная серия подряд означает, что камера перестала выдавать кадры
            if (++consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                fail(CameraUnavailableException(interfaceText("The camera stopped producing frames", "Камера перестала выдавать кадры")))
            }
        }
    }

    /**
     * Сторож: камера может замолчать без единой ошибки — сессия открыта, сбоев нет, а кадров нет.
     * Такое затянутое молчание лечится только перезапуском, который инициирует движок через [onError].
     */
    private fun checkCameraAlive() {
        if (closed) return
        val reference = if (lastFrameNanos == 0L) configuredNanos else lastFrameNanos
        if (System.nanoTime() - reference >= STALL_NANOS) {
            val since = if (lastFrameNanos == 0L) interfaceText("produced no frames after starting", "не выдала ни одного кадра с момента старта") else interfaceText("stopped producing frames", "перестала выдавать кадры")
            fail(CameraUnavailableException(interfaceText("The camera $since (${STALL_NANOS / 1_000_000_000} s without frames)", "Камера $since (тишина ${STALL_NANOS / 1_000_000_000} с)")))
            return
        }
        handler.postDelayed(::checkCameraAlive, WATCHDOG_INTERVAL_MS)
    }

    private companion object {
        const val TAG = "NightWatch/Camera"
        const val MAX_CONSECUTIVE_FAILURES = 60
        const val WATCHDOG_INTERVAL_MS = 2_000L
        const val STALL_NANOS = 10_000_000_000L
    }
}
