package com.nightwatch.noise.server

import android.util.Log
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer

/** Встроенный HTTP-сервер (Ktor, движок CIO). Слушает `0.0.0.0:<port>`, чтобы архив был виден в Wi-Fi-сети. */
class WebServer(private val deps: WebApiDeps) {
    private var engine: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    val isRunning: Boolean get() = engine != null

    /** @throws Exception, если порт занят или сокет не открылся. */
    @Synchronized
    fun start(port: Int) {
        stop()
        Log.i(TAG, "Starting web server on port $port")
        val server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration> =
            embeddedServer(CIO, port = port, host = "0.0.0.0") { installWebApi(deps) }
        try {
            server.start(wait = false)
        } catch (t: Throwable) {
            runCatching { server.stop(gracePeriodMillis = 200, timeoutMillis = 1000) }
            throw t
        }
        engine = server
    }

    @Synchronized
    fun stop() {
        val server = engine ?: return
        engine = null
        runCatching { server.stop(gracePeriodMillis = 300, timeoutMillis = 2000) }
            .onFailure { Log.w(TAG, "Web server stop failed", it) }
    }

    private companion object {
        const val TAG = "NightWatch/Web"
    }
}
