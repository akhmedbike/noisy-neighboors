package com.nightwatch.noise

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.media.MediaMetadataRetriever
import com.nightwatch.noise.core.RecorderHub
import com.nightwatch.noise.core.AppSettings
import com.nightwatch.noise.core.RecordingsDatabase
import com.nightwatch.noise.core.RecordingStore
import com.nightwatch.noise.ntfy.NtfyNotifier
import com.nightwatch.noise.recorder.CameraFraming
import com.nightwatch.noise.server.WebAuth
import com.nightwatch.noise.service.Notifications
import com.nightwatch.noise.storage.CircularStorageManager
import com.nightwatch.noise.storage.CleanupJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class App : Application() {
    lateinit var graph: Graph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = Graph(this)
        Notifications.createChannels(this)
        graph.appScope.launch {
            graph.settings.state.map { it.cleanupIntervalDays }.distinctUntilChanged().collect {
                CleanupJob.schedule(this@App, it)
            }
        }
    }

    companion object {
        fun graph(context: Context): Graph = (context.applicationContext as App).graph
    }
}

/** Ленивый граф синглтонов приложения: живёт, пока жив процесс, и переживает перезапуски Activity и службы. */
class Graph(private val app: Application) {
    val hub = RecorderHub()
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "NW-Io") }

    val settings: AppSettings by lazy { AppSettings(app) }
    val auth: WebAuth by lazy { WebAuth { settings.state.value.serverPin.trim() } }
    val notifier: NtfyNotifier by lazy { NtfyNotifier(hub, appScope) }
    val cameraFraming: CameraFraming by lazy { CameraFraming(app, hub, ioExecutor) }

    private val database: RecordingStore by lazy { RecordingsDatabase(app) }

    val storage: CircularStorageManager by lazy {
        CircularStorageManager(
            directory = recordingsDirectory(),
            store = database,
            mediaDuration = { file -> probeMediaDuration(file) },
        )
    }

    /** Самодостаточная страница веб-архива — читается один раз при первом старте сервера. */
    val webIndexHtml: String by lazy {
        app.assets.open("web/index.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    /** `getExternalFilesDir("Recordings")` не требует разрешений и не виден другим приложениям. */
    private fun recordingsDirectory(): File {
        val preferred = app.getExternalFilesDir("Recordings")
        val dir = preferred ?: File(app.filesDir, "Recordings")
        dir.mkdirs()
        return dir
    }

    /** Длительность медиафайла по метаданным; null — если файл битый (нет moov-atom после обрыва записи). */
    @SuppressLint("NewApi")
    private fun probeMediaDuration(file: File): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0 }
        } catch (_: Throwable) {
            null
        } finally {
            // release() присутствует в платформе давно, но публичным API стал только в 29 — на 26–28 он так же работает
            runCatching { retriever.release() }
        }
    }
}
