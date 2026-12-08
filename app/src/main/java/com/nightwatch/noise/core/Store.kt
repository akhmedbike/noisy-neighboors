package com.nightwatch.noise.core

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class Recording(
    val fileName: String,
    val startedAt: Long,
    val durationMs: Long,
    val sizeBytes: Long,
    val locked: Boolean,
    val kind: RecordingKind,
    val noiseEventCount: Int,
    val maxNoiseDb: Float?,
    val inProgress: Boolean = false,
) {
    val extension: String get() = fileName.substringAfterLast('.', "")
}

data class NoiseEventRecord(
    val fileName: String,
    val startedAt: Long,
    val peakAt: Long,
    val peakDb: Float,
    val durationMs: Long,
    val notified: Boolean,
)

/** Индекс записей и пиков шума. Живёт в SQLite; интерфейс нужен, чтобы логику ротации можно было тестировать на JVM. */
interface RecordingStore {
    fun upsertRecording(fileName: String, startedAt: Long, kind: RecordingKind)

    fun finishRecording(fileName: String, durationMs: Long, sizeBytes: Long)

    fun removeRecording(fileName: String)

    fun setLocked(fileName: String, locked: Boolean)

    fun listRecordings(): List<Recording>

    fun addNoiseEvent(event: NoiseEventRecord)

    fun listNoiseEvents(fileName: String): List<NoiseEventRecord>
}

class RecordingsDatabase(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION), RecordingStore {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE recordings (
                file_name TEXT PRIMARY KEY,
                started_at INTEGER NOT NULL,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                size_bytes INTEGER NOT NULL DEFAULT 0,
                locked INTEGER NOT NULL DEFAULT 0,
                kind TEXT NOT NULL)""",
        )
        db.execSQL(
            """CREATE TABLE noise_events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                file_name TEXT NOT NULL,
                started_at INTEGER NOT NULL,
                peak_at INTEGER NOT NULL,
                peak_dbfs_x10 INTEGER NOT NULL,
                duration_ms INTEGER NOT NULL,
                notified INTEGER NOT NULL DEFAULT 0)""",
        )
        db.execSQL("CREATE INDEX idx_noise_events_file ON noise_events(file_name, started_at)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS noise_events")
        db.execSQL("DROP TABLE IF EXISTS recordings")
        onCreate(db)
    }

    @Synchronized
    override fun upsertRecording(fileName: String, startedAt: Long, kind: RecordingKind) {
        val values = ContentValues().apply {
            put(COL_FILE, fileName)
            put(COL_STARTED, startedAt)
            put(COL_KIND, kind.name)
            put(COL_DURATION, 0L)
            put(COL_SIZE, 0L)
            put(COL_LOCKED, 0)
        }
        writableDatabase.insertWithOnConflict(TABLE_RECORDINGS, null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    @Synchronized
    override fun finishRecording(fileName: String, durationMs: Long, sizeBytes: Long) {
        val values = ContentValues().apply {
            put(COL_DURATION, durationMs)
            put(COL_SIZE, sizeBytes)
        }
        writableDatabase.update(TABLE_RECORDINGS, values, "$COL_FILE = ?", arrayOf(fileName))
    }

    @Synchronized
    override fun removeRecording(fileName: String) {
        val db = writableDatabase
        db.delete(TABLE_EVENTS, "$COL_FILE = ?", arrayOf(fileName))
        db.delete(TABLE_RECORDINGS, "$COL_FILE = ?", arrayOf(fileName))
    }

    @Synchronized
    override fun setLocked(fileName: String, locked: Boolean) {
        val values = ContentValues().apply { put(COL_LOCKED, if (locked) 1 else 0) }
        writableDatabase.update(TABLE_RECORDINGS, values, "$COL_FILE = ?", arrayOf(fileName))
    }

    @Synchronized
    override fun listRecordings(): List<Recording> {
        val cursor = readableDatabase.rawQuery(
            """SELECT r.file_name, r.started_at, r.duration_ms, r.size_bytes, r.locked, r.kind,
                      (SELECT COUNT(*) FROM noise_events e WHERE e.file_name = r.file_name) AS ev_count,
                      (SELECT MAX(e.peak_dbfs_x10) FROM noise_events e WHERE e.file_name = r.file_name) AS ev_max
               FROM recordings r
               ORDER BY r.started_at DESC, r.file_name DESC""",
            null,
        )
        return cursor.use { c ->
            val result = ArrayList<Recording>(c.count)
            while (c.moveToNext()) {
                val kind = runCatching { RecordingKind.valueOf(c.getString(5)) }.getOrDefault(RecordingKind.VIDEO)
                result += Recording(
                    fileName = c.getString(0),
                    startedAt = c.getLong(1),
                    durationMs = c.getLong(2),
                    sizeBytes = c.getLong(3),
                    locked = c.getInt(4) != 0,
                    kind = kind,
                    noiseEventCount = c.getInt(6),
                    maxNoiseDb = if (c.isNull(7)) null else c.getInt(7) / 10f,
                )
            }
            result
        }
    }

    @Synchronized
    override fun addNoiseEvent(event: NoiseEventRecord) {
        val values = ContentValues().apply {
            put(COL_FILE, event.fileName)
            put(COL_STARTED, event.startedAt)
            put("peak_at", event.peakAt)
            put("peak_dbfs_x10", Math.round(event.peakDb * 10f))
            put(COL_DURATION, event.durationMs)
            put("notified", if (event.notified) 1 else 0)
        }
        writableDatabase.insert(TABLE_EVENTS, null, values)
    }

    @Synchronized
    override fun listNoiseEvents(fileName: String): List<NoiseEventRecord> {
        val cursor = readableDatabase.query(
            TABLE_EVENTS,
            arrayOf(COL_STARTED, "peak_at", "peak_dbfs_x10", COL_DURATION, "notified"),
            "$COL_FILE = ?",
            arrayOf(fileName),
            null,
            null,
            "$COL_STARTED ASC",
        )
        return cursor.use { c ->
            val result = ArrayList<NoiseEventRecord>(c.count)
            while (c.moveToNext()) {
                result += NoiseEventRecord(
                    fileName = fileName,
                    startedAt = c.getLong(0),
                    peakAt = c.getLong(1),
                    peakDb = c.getInt(2) / 10f,
                    durationMs = c.getLong(3),
                    notified = c.getInt(4) != 0,
                )
            }
            result
        }
    }

    private companion object {
        const val DB_NAME = "nightwatch.db"
        const val DB_VERSION = 1
        const val TABLE_RECORDINGS = "recordings"
        const val TABLE_EVENTS = "noise_events"
        const val COL_FILE = "file_name"
        const val COL_STARTED = "started_at"
        const val COL_DURATION = "duration_ms"
        const val COL_SIZE = "size_bytes"
        const val COL_LOCKED = "locked"
        const val COL_KIND = "kind"
    }
}
