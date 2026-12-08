package com.nightwatch.noise.recorder

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.Surface
import com.nightwatch.noise.core.RecorderHub
import com.nightwatch.noise.core.ServicePhase
import java.util.concurrent.Executor

/** Просмотр кадра до записи. Владение камерой передаётся регистратору на его рабочем потоке. */
class CameraFraming(
    private val context: Context,
    private val hub: RecorderHub,
    private val io: Executor,
) {
    class Display internal constructor(internal val texture: SurfaceTexture) {
        internal val surface = Surface(texture)
        @Volatile internal var closed = false
    }

    private data class Session(val display: Display, val camera: CameraSource, val renderer: GlVideoRenderer) {
        fun release() {
            try {
                camera.stop()
            } finally {
                renderer.release()
            }
        }
    }

    private var active: Session? = null

    fun show(texture: SurfaceTexture, plan: CameraPlan, onError: () -> Unit): Display {
        val display = Display(texture)
        io.execute { open(display, plan, onError) }
        return display
    }

    @Synchronized
    private fun open(display: Display, plan: CameraPlan, onError: () -> Unit) {
        val phase = hub.phase.value
        if (display.closed || !hub.uiVisible.value || hub.retryAt.value != null ||
            (phase != ServicePhase.STOPPED && phase != ServicePhase.WEB_ONLY)
        ) return
        releaseCamera()
        val fail: (Throwable) -> Unit = {
            io.execute {
                releaseCamera(display)
                if (!display.closed) onError()
            }
        }
        runCatching {
            val renderer = GlVideoRenderer(plan.outputWidth, plan.outputHeight, plan.clockwiseDegrees, 0L, fail)
            val camera = CameraSource(context, plan, fail)
            active = Session(display, camera, renderer)
            renderer.attachPreview(display.surface)
            val input = renderer.createCameraSurface(plan.streamWidth, plan.streamHeight)
            renderer.beginRendering()
            camera.start(input)
        }.onFailure(fail)
    }

    fun close(display: Display) {
        display.closed = true
        io.execute {
            releaseCamera(display)
            display.surface.release()
            display.texture.release()
        }
    }

    @Synchronized
    fun releaseCamera(display: Display? = null) {
        val session = active ?: return
        if (display != null && session.display !== display) return
        active = null
        session.release()
    }
}
