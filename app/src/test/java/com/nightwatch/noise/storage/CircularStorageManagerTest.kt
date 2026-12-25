package com.nightwatch.noise.storage

import com.nightwatch.noise.InMemoryRecordingStore
import com.nightwatch.noise.core.NoiseEventRecord
import com.nightwatch.noise.core.RecordingKind
import com.nightwatch.noise.core.StorageLimit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CircularStorageManagerTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var store: InMemoryRecordingStore
    private var probe: (File) -> Long? = { 1000L }
    private lateinit var manager: CircularStorageManager

    private val base = 1_767_656_000_000L

    @Before
    fun setUp() {
        dir = temp.newFolder("Recordings")
        store = InMemoryRecordingStore()
        manager = CircularStorageManager(dir, store, mediaDuration = { file -> probe(file) })
    }

    /** Создаёт завершённый файл записи с индексом; возвращает имя. */
    private fun recording(index: Int, size: Int, kind: RecordingKind = RecordingKind.VIDEO): String {
        val (file, startedAt) = manager.createSegmentFile(base + index * 60_000L, kind)
        file.writeBytes(ByteArray(size) { 7 })
        manager.onSegmentStarted(file, startedAt, kind)
        manager.onSegmentFinished(file, 60_000L)
        return file.name
    }

    private fun exists(name: String) = File(dir, name).exists()

    @Test
    fun cleanupUsesEndTimeAndSkipsProtectedAndActiveRecordings() {
        manager = CircularStorageManager(dir, store, clock = { base + 3 * 86_400_000L + 180_000L })
        val expired = recording(0, 10, RecordingKind.AUDIO)
        val locked = recording(1, 10)
        val boundary = recording(2, 10)
        val recent = recording(3, 10)
        val (active, start) = manager.createSegmentFile(base - 60_000L, RecordingKind.VIDEO)
        active.writeBytes(ByteArray(10))
        manager.onSegmentStarted(active, start, RecordingKind.VIDEO)
        manager.setLocked(locked, true)

        assertEquals(0, manager.deleteExpired(3) { false })
        assertEquals(1, manager.deleteExpired(3))
        assertFalse(exists(expired))
        assertTrue(exists(locked) && exists(boundary) && exists(recent) && active.exists())
        assertEquals(0, manager.deleteSelected(setOf(active.name, locked)))
        assertEquals(4, manager.listRecordings().size)
    }

    @Test
    fun segmentNamesFollowSpecAndAvoidCollisions() {
        val nameRegex = Regex("""^REC_\d{4}-\d{2}-\d{2}_\d{2}-\d{2}-\d{2}\.mp4$""")
        val (first, startedAt) = manager.createSegmentFile(base, RecordingKind.VIDEO)
        assertTrue(first.name, nameRegex.matches(first.name))
        assertEquals(dir.canonicalFile, first.canonicalFile.parentFile)
        assertEquals(startedAt, manager.parseStartTime(first.name))

        first.writeBytes(ByteArray(8))
        val (second, secondStart) = manager.createSegmentFile(base, RecordingKind.VIDEO)
        assertNotEqualsFiles(first.name, second.name)
        assertEquals(startedAt + 1000L, secondStart)

        assertTrue(manager.createSegmentFile(base, RecordingKind.AUDIO).first.name.endsWith(".m4a"))
    }

    private fun assertNotEqualsFiles(a: String, b: String) = assertTrue("$a must differ from $b", a != b)

    @Test
    fun limitDeletesOldestUnlockedFirstAndKeepsLocked() {
        val first = recording(0, 100)
        val second = recording(1, 200)
        val third = recording(2, 300)
        val fourth = recording(3, 400)
        manager.setLocked(first, true) // самый старый, но защищённый

        // Архив 1000 байт, лимит 600: уходят второй (200) и третий (300), остаётся 500
        manager.enforceLimitBytes(600)

        assertFalse(exists(second))
        assertFalse(exists(third))
        assertTrue("locked file must survive", exists(first))
        assertTrue(exists(fourth))
        assertEquals(setOf(first, fourth), store.listRecordings().map { it.fileName }.toSet())
    }

    @Test
    fun allLockedFilesSurviveEvenWhenOverLimit() {
        val names = listOf(recording(0, 100), recording(1, 200), recording(2, 300))
        names.forEach { manager.setLocked(it, true) }

        manager.enforceLimitBytes(0)

        names.forEach { assertTrue(exists(it)) }
        assertEquals(3, store.listRecordings().size)
    }

    @Test
    fun segmentBeingWrittenIsNeverDeleted() {
        val old = recording(0, 100)
        val (current, startedAt) = manager.createSegmentFile(base + 60_000L, RecordingKind.VIDEO)
        current.writeBytes(ByteArray(50))
        manager.onSegmentStarted(current, startedAt, RecordingKind.VIDEO)

        manager.enforceLimitBytes(0)

        assertFalse(exists(old))
        assertTrue(exists(current.name))
        assertTrue(manager.isInProgress(current.name))
        assertFalse("explicit delete must refuse in-progress file", manager.delete(current.name))
        assertTrue(exists(current.name))
    }

    @Test
    fun lowFreeSpaceTriggersCleanupRegardlessOfLimit() {
        val small = CircularStorageManager(dir, store, { 1000L }, minFreeBytes = Long.MAX_VALUE / 4)
        recording(0, 100)
        recording(1, 200)

        small.enforceLimitBytes(Long.MAX_VALUE)

        assertEquals(0, store.listRecordings().size)
    }

    @Test
    fun deleteRemovesFileIndexAndEvents() {
        val name = recording(0, 100)
        manager.addNoiseEvent(NoiseEventRecord(name, base, base + 100, -20f, 500L, true))

        assertTrue(manager.delete(name))

        assertFalse(exists(name))
        assertTrue(store.listRecordings().isEmpty())
        assertTrue(store.listNoiseEvents(name).isEmpty())
        assertFalse(manager.delete(name))
    }

    @Test
    fun resolveFileRejectsUnsafeAndUnknownNames() {
        val name = recording(0, 10)

        assertNotNull(manager.resolveFile(name))
        assertNull(manager.resolveFile("../Recordings"))
        assertNull(manager.resolveFile("../${dir.name}/$name"))
        assertNull(manager.resolveFile("settings.xml"))
        assertNull(manager.resolveFile("REC_2020-01-01_00-00-00.mp4")) // корректное имя, но файла нет
    }

    @Test
    fun scanRegistersValidFilesAndRemovesBrokenOnesAndStaleRows() {
        val (valid, validStart) = manager.createSegmentFile(base, RecordingKind.VIDEO)
        valid.writeBytes(ByteArray(10))
        val (broken, _) = manager.createSegmentFile(base + 5000L, RecordingKind.AUDIO)
        broken.writeBytes(ByteArray(10))
        File(dir, "REC_not-a-date.mp4").writeBytes(ByteArray(3))
        File(dir, "leftover.tmp").writeBytes(ByteArray(3))
        store.upsertRecording("REC_2000-01-01_00-00-00.mp4", 0L, RecordingKind.VIDEO) // строки без файла
        probe = { file -> if (file == broken) null else 5000L }

        manager.scan()

        val validRow = store.listRecordings().single()
        assertEquals(valid.name, validRow.fileName)
        assertEquals(validStart, validRow.startedAt)
        assertEquals(5000L, validRow.durationMs)
        assertFalse("unplayable leftover must be deleted", exists(broken.name))
        assertFalse(exists("REC_not-a-date.mp4"))
        assertFalse(exists("leftover.tmp"))
    }

    @Test
    fun listRecordingsMarksSegmentInProgress() {
        val done = recording(0, 100)
        val (current, startedAt) = manager.createSegmentFile(base + 60_000L, RecordingKind.VIDEO)
        manager.onSegmentStarted(current, startedAt, RecordingKind.VIDEO)

        val listed = store.let { manager.listRecordings().associateBy { it.fileName } }

        assertFalse(listed.getValue(done).inProgress)
        assertTrue(listed.getValue(current.name).inProgress)
    }

    @Test
    fun usageReportsArchiveLockedAndPolicyLimit() {
        val first = recording(0, 100)
        recording(1, 200)
        manager.setLocked(first, true)

        val fixed = manager.usage(StorageLimit.GB_8)
        assertEquals(300L, fixed.archiveBytes)
        assertEquals(100L, fixed.lockedBytes)
        assertEquals(2, fixed.recordingCount)
        assertEquals(8L shl 30, fixed.limitBytes)

        val auto = manager.usage(StorageLimit.AUTO_80)
        assertEquals(dir.totalSpace / 10 * 8, auto.limitBytes)
    }
}
