package com.nightwatch.noise

import com.nightwatch.noise.core.NoiseEventRecord
import com.nightwatch.noise.core.Recording
import com.nightwatch.noise.core.RecordingKind
import com.nightwatch.noise.core.RecordingStore

/** Индекс записей в памяти — для JVM-тестов ротации и веб-API. */
class InMemoryRecordingStore : RecordingStore {
    val recordings = LinkedHashMap<String, Recording>()
    val events = ArrayList<NoiseEventRecord>()

    override fun upsertRecording(fileName: String, startedAt: Long, kind: RecordingKind) {
        recordings.putIfAbsent(fileName, Recording(fileName, startedAt, 0, 0, false, kind, 0, null))
    }

    override fun finishRecording(fileName: String, durationMs: Long, sizeBytes: Long) {
        val row = recordings[fileName] ?: return
        recordings[fileName] = row.copy(durationMs = durationMs, sizeBytes = sizeBytes)
    }

    override fun removeRecording(fileName: String) {
        recordings.remove(fileName)
        events.removeAll { it.fileName == fileName }
    }

    override fun setLocked(fileName: String, locked: Boolean) {
        val row = recordings[fileName] ?: return
        recordings[fileName] = row.copy(locked = locked)
    }

    override fun listRecordings(): List<Recording> = recordings.values.map { row ->
        val own = events.filter { it.fileName == row.fileName }
        row.copy(noiseEventCount = own.size, maxNoiseDb = own.maxOfOrNull { it.peakDb })
    }

    override fun addNoiseEvent(event: NoiseEventRecord) {
        events += event
    }

    override fun listNoiseEvents(fileName: String): List<NoiseEventRecord> =
        events.filter { it.fileName == fileName }.sortedBy { it.startedAt }
}
