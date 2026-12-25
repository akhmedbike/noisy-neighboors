package com.nightwatch.noise.storage

import android.util.Log
import com.nightwatch.noise.core.NoiseEventRecord
import com.nightwatch.noise.core.Recording
import com.nightwatch.noise.core.RecordingKind
import com.nightwatch.noise.core.RecordingStore
import com.nightwatch.noise.core.StorageLimit
import com.nightwatch.noise.core.StorageUsage
import java.io.File
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Архив записей с циклической перезаписью.
 *
 * Каталог — `getExternalFilesDir("Recordings")`, имена `REC_YYYY-MM-DD_HH-mm-ss.mp4|m4a`.
 * Индекс (длительность, размер, признак «защищён», пики шума) лежит в [RecordingStore].
 * При превышении лимита удаляются самые старые незащищённые файлы (FIFO); защищённые не трогаются.
 */
class CircularStorageManager(
    val directory: File,
    private val store: RecordingStore,
    /** Длительность медиафайла в мс либо null, если файл не читается плеером (не завершён муксером). */
    private val mediaDuration: (File) -> Long? = { null },
    /** Независимо от лимита не занимаем под архив последние свободные байты. */
    private val minFreeBytes: Long = 512L * 1024 * 1024,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val inProgress: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val nameRegex = Regex("""^REC_(\d{4}-\d{2}-\d{2}_\d{2}-\d{2}-\d{2})\.(mp4|m4a)$""")
    private val timeFormat = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US) }

    @Volatile
    var limitPolicy: StorageLimit = StorageLimit.AUTO_80

    fun ensureDirectory(): Boolean = directory.isDirectory || directory.mkdirs()

    fun kindOf(fileName: String): RecordingKind? = when (fileName.substringAfterLast('.', "")) {
        RecordingKind.VIDEO.extension -> RecordingKind.VIDEO
        RecordingKind.AUDIO.extension -> RecordingKind.AUDIO
        else -> null
    }

    fun parseStartTime(fileName: String): Long? {
        val match = nameRegex.matchEntire(fileName) ?: return null
        return try {
            timeFormat.get()!!.parse(match.groupValues[1])?.time
        } catch (_: ParseException) {
            null
        }
    }

    /**
     * Сверяет каталог с индексом: подбирает неизвестные файлы, удаляет битые
     * и «хвосты» записей, оборванных до записи moov-atom (процесс убит, батарея села).
     */
    @Synchronized
    fun scan() {
        ensureDirectory()
        val known = store.listRecordings().associateBy { it.fileName }.toMutableMap()
        val files = directory.listFiles() ?: return
        for (file in files) {
            val name = file.name
            if (!file.isFile) continue
            if (name.endsWith(".tmp") || (name.startsWith("REC_") && parseStartTime(name) == null)) {
                file.delete()
                continue
            }
            val kind = kindOf(name) ?: continue
            val startedAt = parseStartTime(name) ?: continue
            val row = known.remove(name)
            if (row != null && row.durationMs > 0) continue // уже проиндексирован и завершён
            val duration = mediaDuration(file)
            if (duration != null && duration > 0) {
                if (row == null) store.upsertRecording(name, startedAt, kind)
                store.finishRecording(name, duration, file.length())
            } else {
                Log.w(TAG, "Deleting unplayable leftover ${file.name}")
                file.delete()
                store.removeRecording(name)
            }
        }
        for (stale in known.values) store.removeRecording(stale.fileName)
        enforceLimit()
    }

    fun createSegmentFile(requestedStart: Long, kind: RecordingKind): Pair<File, Long> {
        ensureDirectory()
        val fmt = timeFormat.get()!!
        var start = requestedStart
        while (true) {
            val file = File(directory, "REC_" + fmt.format(Date(start)) + "." + kind.extension)
            if (!file.exists()) return file to start
            start += 1000L // имя занято — уходим на секунду вперёд
        }
    }

    fun onSegmentStarted(file: File, startedAt: Long, kind: RecordingKind) {
        inProgress.add(file.name)
        store.upsertRecording(file.name, startedAt, kind)
    }

    fun onSegmentFinished(file: File, durationMs: Long) {
        inProgress.remove(file.name)
        store.finishRecording(file.name, durationMs, file.length())
    }

    fun onSegmentAborted(file: File) {
        inProgress.remove(file.name)
        file.delete()
        store.removeRecording(file.name)
    }

    fun isInProgress(fileName: String): Boolean = fileName in inProgress

    fun listRecordings(): List<Recording> =
        store.listRecordings().map { row ->
            if (row.fileName !in inProgress) return@map row
            // Идущий сегмент: размер и длительность попадут в индекс при финализации, пока показываем текущие
            val elapsedMs = (clock() - row.startedAt).coerceAtLeast(0L)
            row.copy(inProgress = true, durationMs = elapsedMs, sizeBytes = File(directory, row.fileName).length())
        }

    fun listNoiseEvents(fileName: String): List<NoiseEventRecord> = store.listNoiseEvents(fileName)

    fun addNoiseEvent(event: NoiseEventRecord) = store.addNoiseEvent(event)

    @Synchronized
    fun setLocked(fileName: String, locked: Boolean) = store.setLocked(fileName, locked)

    fun deleteSelected(names: Set<String>): Int = deleteMatching { it.fileName in names }

    fun deleteExpired(days: Int, stillEnabled: () -> Boolean = { true }): Int {
        require(days > 0)
        val cutoff = clock() - days * 86_400_000L
        return deleteMatching { it.startedAt < cutoff - it.durationMs && stillEnabled() }
    }

    @Synchronized
    private fun deleteMatching(matches: (Recording) -> Boolean): Int =
        store.listRecordings().count {
            !it.locked && it.durationMs > 0 && matches(it) && delete(it.fileName)
        }

    /** Удаляет файл и индекс. Файл, который сейчас пишется, удалить нельзя. */
    @Synchronized
    fun delete(fileName: String): Boolean {
        val file = resolveFile(fileName) ?: return false
        if (fileName in inProgress) return false
        val deleted = file.delete()
        if (deleted || !file.exists()) store.removeRecording(fileName)
        return deleted || !file.exists()
    }

    /** Безопасно превращает имя из URL в файл: только наши имена и только внутри каталога архива. */
    fun resolveFile(name: String): File? {
        if (!SAFE_NAME.matches(name)) return null
        val file = File(directory, name)
        if (!file.isFile) return null
        val parent = file.canonicalFile.parentFile ?: return null
        return if (parent == directory.canonicalFile) file else null
    }

    fun usage(policy: StorageLimit = limitPolicy): StorageUsage {
        val files = directory.listFiles()
        var archive = 0L
        var count = 0
        if (files != null) {
            for (f in files) {
                if (!f.isFile) continue
                archive += f.length()
                if (f.name.startsWith("REC_")) count++
            }
        }
        val total = maxOf(directory.totalSpace, 0L)
        val free = maxOf(directory.usableSpace, 0L)
        var locked = 0L
        for (r in store.listRecordings()) {
            if (r.locked) locked += File(directory, r.fileName).length()
        }
        return StorageUsage(
            archiveBytes = archive,
            limitBytes = policy.limitBytes(total),
            freeBytes = free,
            totalBytes = total,
            lockedBytes = locked,
            recordingCount = count,
        )
    }

    /** FIFO-ротация: удаляет самые старые незащищённые записи, пока архив не уложится в лимит политики. */
    fun enforceLimit(policy: StorageLimit = limitPolicy) =
        enforceLimitBytes(policy.limitBytes(maxOf(directory.totalSpace, 0L)))

    /**
     * Удаляет самые старые незащищённые записи (FIFO), пока архив не станет меньше [limitBytes]
     * и на диске не останется свободными минимум [minFreeBytes] байт.
     * Защищённые файлы и файл, который пишется прямо сейчас, не трогаются никогда.
     */
    @Synchronized
    fun enforceLimitBytes(limitBytes: Long) {
        var archive = 0L
        var free = maxOf(directory.usableSpace, 0L)
        val files = directory.listFiles()
        if (files != null) {
            for (f in files) {
                if (f.isFile) archive += f.length()
            }
        }
        if (!isOver(archive, limitBytes, free)) return
        val candidates = store.listRecordings()
            .filter { !it.locked && it.fileName !in inProgress }
            .sortedBy { it.startedAt }
        for (rec in candidates) {
            if (!isOver(archive, limitBytes, free)) break
            val file = File(directory, rec.fileName)
            if (!file.exists()) {
                store.removeRecording(rec.fileName)
                continue
            }
            val length = file.length()
            if (file.delete()) {
                store.removeRecording(rec.fileName)
                archive -= length
                free += length
                Log.i(TAG, "Storage limit reached, deleted oldest recording ${rec.fileName}")
            }
        }
    }

    private fun isOver(archive: Long, limit: Long, free: Long): Boolean = archive > limit || free < minFreeBytes

    companion object {
        private const val TAG = "NightWatch/Storage"
        private val SAFE_NAME = Regex("""^REC_\d{4}-\d{2}-\d{2}_\d{2}-\d{2}-\d{2}\.(mp4|m4a)$""")
    }
}
