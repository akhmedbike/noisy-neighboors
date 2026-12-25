package com.nightwatch.noise.server

import com.nightwatch.noise.InMemoryRecordingStore
import com.nightwatch.noise.core.NoiseEventRecord
import com.nightwatch.noise.core.RecordingKind
import com.nightwatch.noise.core.RecordingSchedule
import com.nightwatch.noise.storage.CircularStorageManager
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class WebApiTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var store: InMemoryRecordingStore
    private lateinit var storage: CircularStorageManager
    private val control = FakeControl()
    private val auth = WebAuth { pin }
    private val html = "<!doctype html><title>NightWatch</title>"
    private val payload = ByteArray(1000) { (it * 31).toByte() }
    private val json = Json { ignoreUnknownKeys = true }
    private val startedAt = 1_767_656_000_000L

    @Volatile
    private var pin = ""

    @Before
    fun setUp() {
        dir = temp.newFolder("Recordings")
        store = InMemoryRecordingStore()
        storage = CircularStorageManager(dir, store, mediaDuration = { 1000L })
        File(dir, NAME).writeBytes(payload)
        storage.onSegmentStarted(File(dir, NAME), startedAt, RecordingKind.VIDEO)
        storage.onSegmentFinished(File(dir, NAME), 900_000L)
    }

    private fun deps() = WebApiDeps(storage, control, auth, html)

    private fun withApp(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { installWebApi(deps()) }
        block()
    }

    private fun basic(user: String, password: String): String =
        "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray())

    private fun jsonObject(text: String) = Json.parseToJsonElement(text).jsonObject

    // ------------------------------------------------------------ статика и JSON

    @Test
    fun bulkDeleteChecksPinAndCurrentProtectionAndOnlyDeletesSelected() = withApp {
        pin = "1234"
        fun extra(offset: Long): File {
            val (file, time) = storage.createSegmentFile(startedAt + offset, RecordingKind.AUDIO)
            file.writeBytes(payload)
            storage.onSegmentStarted(file, time, RecordingKind.AUDIO)
            storage.onSegmentFinished(file, 1000L)
            return file
        }
        val protected = extra(1000L)
        val other = extra(2000L)
        val second = extra(3000L)
        val body = """{"names":["$NAME","$NAME","${protected.name}","${second.name}","../invalid"]}"""
        storage.setLocked(protected.name, true)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/recordings/delete") {
            contentType(ContentType.Application.Json)
            setBody(body)
        }.status)
        val response = client.post("/api/recordings/delete") {
            header(HttpHeaders.Authorization, basic("user", pin))
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("2", jsonObject(response.bodyAsText()).getValue("deleted").jsonPrimitive.content)
        assertTrue(protected.exists() && other.exists())
        assertFalse(File(dir, NAME).exists() || second.exists())
        assertEquals(2, storage.listRecordings().size)
    }

    @Test
    fun indexServesSelfContainedHtml() = withApp {
        val response = client.get("/")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("text/html; charset=utf-8", response.headers[HttpHeaders.ContentType])
        assertTrue(response.bodyAsText().contains("NightWatch"))
        assertEquals(HttpStatusCode.OK, client.get("/index.html").status)
    }

    @Test
    fun statusEndpointReportsStateAndDelegatesToControl() = withApp {
        val status = client.get("api/status")
        assertEquals(HttpStatusCode.OK, status.status)
        assertTrue(status.headers[HttpHeaders.ContentType]!!.startsWith("application/json"))
        val body = jsonObject(status.bodyAsText())
        assertEquals("RECORDING", body.getValue("phase").jsonPrimitive.content)
        assertEquals("-35", body.getValue("noiseThresholdDbFs").jsonPrimitive.content)
        assertEquals("false", body.getValue("blockedBySystem").jsonPrimitive.content)
        assertEquals(1, control.statusCalls)
    }

    @Test
    fun statusTellsWhenSystemBlockedCapture() = withApp {
        control.blocked = true
        val body = jsonObject(client.get("api/status").bodyAsText())
        assertEquals("true", body.getValue("blockedBySystem").jsonPrimitive.content)
    }

    @Test
    fun recordingsListIsNewestFirstWithNoiseSummary() = withApp {
        val older = "REC_2020-01-01_00-00-00.mp4"
        File(dir, older).writeBytes(ByteArray(10))
        store.upsertRecording(older, startedAt - 60_000L, RecordingKind.AUDIO)
        storage.addNoiseEvent(NoiseEventRecord(NAME, startedAt + 1000L, startedAt + 1200L, -18.5f, 600L, true))

        val list = Json.parseToJsonElement(client.get("api/recordings").bodyAsText()).jsonArray

        assertEquals(NAME, list[0].jsonObject.getValue("name").jsonPrimitive.content)
        assertEquals(1, list[0].jsonObject.getValue("noiseEventCount").jsonPrimitive.content.toInt())
        assertEquals(-18.5f, list[0].jsonObject.getValue("maxNoiseDb").jsonPrimitive.content.toFloat(), 0.001f)
        assertEquals("audio", list[1].jsonObject.getValue("kind").jsonPrimitive.content)
    }

    // ------------------------------------------------------------ медиа и Range

    @Test
    fun fullMediaResponseOffersRangeSupport() = withApp {
        val response = client.get("recordings/$NAME")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("bytes", response.headers[HttpHeaders.AcceptRanges])
        assertEquals("1000", response.headers[HttpHeaders.ContentLength])
        assertTrue(response.headers[HttpHeaders.ContentDisposition]!!.startsWith("inline; filename=\"$NAME\""))
        assertEquals("video/mp4", response.headers[HttpHeaders.ContentType])
        assertArrayEquals(payload, response.readRawBytes())
    }

    @Test
    fun rangeWithStartAndEndReturns206AndExactSlice() = withApp {
        val response = client.get("recordings/$NAME") { header(HttpHeaders.Range, "bytes=100-199") }
        assertEquals(HttpStatusCode.PartialContent, response.status)
        assertEquals("bytes 100-199/1000", response.headers[HttpHeaders.ContentRange])
        assertEquals("100", response.headers[HttpHeaders.ContentLength])
        assertEquals("bytes", response.headers[HttpHeaders.AcceptRanges])
        assertArrayEquals(payload.copyOfRange(100, 200), response.readRawBytes())
    }

    @Test
    fun openEndedRangeRunsToFileEnd() = withApp {
        val response = client.get("recordings/$NAME") { header(HttpHeaders.Range, "bytes=900-") }
        assertEquals(HttpStatusCode.PartialContent, response.status)
        assertEquals("bytes 900-999/1000", response.headers[HttpHeaders.ContentRange])
        assertArrayEquals(payload.copyOfRange(900, 1000), response.readRawBytes())
    }

    @Test
    fun suffixRangeReturnsLastBytes() = withApp {
        val response = client.get("recordings/$NAME") { header(HttpHeaders.Range, "bytes=-50") }
        assertEquals(HttpStatusCode.PartialContent, response.status)
        assertEquals("bytes 950-999/1000", response.headers[HttpHeaders.ContentRange])
        assertArrayEquals(payload.copyOfRange(950, 1000), response.readRawBytes())
    }

    @Test
    fun rangePastEndIsClampedToFileSize() = withApp {
        val response = client.get("recordings/$NAME") { header(HttpHeaders.Range, "bytes=990-5000") }
        assertEquals(HttpStatusCode.PartialContent, response.status)
        assertTrue(response.headers[HttpHeaders.ContentRange]!!.endsWith("-999/1000"))
        assertArrayEquals(payload.copyOfRange(990, 1000), response.readRawBytes())
    }

    @Test
    fun rangeBeyondFileSizeIsNotSatisfiable() = withApp {
        val response = client.get("recordings/$NAME") { header(HttpHeaders.Range, "bytes=5000-6000") }
        assertEquals(HttpStatusCode.RequestedRangeNotSatisfiable, response.status)
        assertEquals("bytes */1000", response.headers[HttpHeaders.ContentRange])
    }

    @Test
    fun downloadEndpointSendsAttachment() = withApp {
        val response = client.get("recordings/$NAME/download")
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.headers[HttpHeaders.ContentDisposition]!!.startsWith("attachment; filename=\"$NAME\""))
        assertArrayEquals(payload, response.readRawBytes())
    }

    @Test
    fun unknownRecordingIs404() = withApp {
        assertEquals(HttpStatusCode.NotFound, client.get("recordings/REC_2000-01-01_00-00-00.mp4").status)
        assertEquals(HttpStatusCode.NotFound, client.get("recordings/..%2F..%2Fsecret").status)
    }

    // ------------------------------------------------------------ управление и файлы

    @Test
    fun remoteStartStopAndTestCallControl() = withApp {
        assertEquals(HttpStatusCode.OK, client.post("api/record/start").status)
        assertEquals(1, control.startCalls)
        assertEquals(HttpStatusCode.OK, client.post("api/record/stop").status)
        assertEquals(1, control.stopCalls)
        val notificationTest = client.post("api/ntfy/test")
        assertEquals(HttpStatusCode.OK, notificationTest.status)
        assertTrue(notificationTest.bodyAsText().contains("ntfy test started"))
        assertEquals(1, control.testCalls)

        control.startResult = StartResult.NO_PERMISSION
        val rejected = client.post("api/record/start")
        assertEquals(HttpStatusCode.Conflict, rejected.status)
        assertTrue(rejected.bodyAsText().contains("Could not start recording"))
    }

    @Test
    fun remoteStartNeverClaimsSuccessWhenCaptureIsBlocked() = withApp {
        // Регрессия: браузеру отвечали «Запись запущена» до того, как служба решала, есть ли у неё
        // право на камеру и микрофон, — при запуске из фона запись «идёт», а в файлах тишина
        control.startResult = StartResult.BLOCKED_BY_SYSTEM
        val blocked = client.post("api/record/start")
        assertEquals(HttpStatusCode.Conflict, blocked.status)
        val body = jsonObject(blocked.bodyAsText())
        assertTrue(body.getValue("error").jsonPrimitive.content.contains("Android blocked"))
        assertFalse(body.containsKey("ok"))

        control.startResult = StartResult.UNAVAILABLE
        assertEquals(HttpStatusCode.ServiceUnavailable, client.post("api/record/start").status)

        control.startResult = StartResult.STARTED
        assertEquals(HttpStatusCode.OK, client.post("api/record/start").status)
        assertEquals(3, control.startCalls)
    }

    @Test
    fun lockEventsAndDelete() = withApp {
        val lock = client.post("api/recordings/$NAME/lock") {
            contentType(ContentType.Application.Json)
            setBody("""{"locked":true}""")
        }
        assertEquals(HttpStatusCode.OK, lock.status)
        assertTrue(store.recordings.getValue(NAME).locked)

        storage.addNoiseEvent(NoiseEventRecord(NAME, startedAt + 10_000L, startedAt + 10_400L, -21f, 900L, true))
        val events = Json.parseToJsonElement(client.get("api/recordings/$NAME/events").bodyAsText()).jsonArray
        val event = events.single().jsonObject
        assertEquals(-21f, event.getValue("peakDb").jsonPrimitive.content.toFloat(), 0.001f)
        assertEquals("true", event.getValue("notified").jsonPrimitive.content)

        assertEquals(HttpStatusCode.OK, client.post("api/recordings/$NAME/delete").status)
        assertFalse(File(dir, NAME).exists())
        assertTrue(store.listRecordings().isEmpty())
        assertEquals(HttpStatusCode.NotFound, client.get("recordings/$NAME").status)
        assertEquals(HttpStatusCode.NotFound, client.post("api/recordings/$NAME/delete").status) // повторное удаление
    }

    @Test
    fun lockRequiresJsonBody() = withApp {
        val bad = client.post("api/recordings/$NAME/lock")
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        assertFalse(store.recordings.getValue(NAME).locked)
    }

    // ------------------------------------------------------------ авторизация

    @Test
    fun withoutPinEverythingIsOpen() = withApp {
        val authInfo = jsonObject(client.get("api/auth").bodyAsText())
        assertEquals("false", authInfo.getValue("pinRequired").jsonPrimitive.content)
        assertEquals("true", authInfo.getValue("authorized").jsonPrimitive.content)
        assertEquals(HttpStatusCode.OK, client.get("api/status").status)
    }

    @Test
    fun pinProtectsApiAndMedia() = withApp {
        pin = "4321"
        assertEquals(HttpStatusCode.Unauthorized, client.get("api/status").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("api/recordings").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("recordings/$NAME").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("api/record/stop").status)

        val wrong = client.post("api/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"pin":"0000"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, wrong.status)

        val login = client.post("api/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"pin":"4321"}""")
        }
        assertEquals(HttpStatusCode.OK, login.status)
        val setCookie = login.headers[HttpHeaders.SetCookie]!!
        assertTrue(setCookie, setCookie.contains("HttpOnly") && setCookie.contains("SameSite=Strict"))
        val cookie = setCookie.substringBefore(';')
        assertTrue(cookie.startsWith("nw_session="))

        // Cookie сессии работает и для API, и для медиа (её автоматически прикладывает <video>)
        assertEquals(HttpStatusCode.OK, client.get("api/status") { header(HttpHeaders.Cookie, cookie) }.status)
        val media = client.get("recordings/$NAME") {
            header(HttpHeaders.Cookie, cookie)
            header(HttpHeaders.Range, "bytes=0-9")
        }
        assertEquals(HttpStatusCode.PartialContent, media.status)

        // Basic Auth: любое имя пользователя, PIN — пароль
        assertEquals(HttpStatusCode.OK, client.get("api/status") { header(HttpHeaders.Authorization, basic("admin", "4321")) }.status)
        assertEquals(HttpStatusCode.OK, client.get("recordings/$NAME") { header(HttpHeaders.Authorization, basic("x", "4321")) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("api/status") { header(HttpHeaders.Authorization, basic("admin", "1111")) }.status)

        // Страница и статус авторизации остаются публичными — иначе не показать форму PIN
        assertEquals(HttpStatusCode.OK, client.get("/").status)
        val authInfo = jsonObject(client.get("api/auth").bodyAsText())
        assertEquals("true", authInfo.getValue("pinRequired").jsonPrimitive.content)

        // Выход закрывает сессию
        assertEquals(HttpStatusCode.OK, client.post("api/logout") { header(HttpHeaders.Cookie, cookie) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("api/status") { header(HttpHeaders.Cookie, cookie) }.status)
    }

    @Test
    fun scheduleUpdateRequiresArchiveAuthAndValidTimes() = withApp {
        pin = "1234"
        suspend fun submit(body: String, authenticated: Boolean) = client.put("/api/schedule") {
            if (authenticated) header(HttpHeaders.Authorization, basic("viewer", pin))
            contentType(ContentType.Application.Json)
            setBody(body)
        }

        val valid = """{"enabled":true,"startMinute":1380,"endMinute":420}"""
        assertEquals(HttpStatusCode.Unauthorized, submit(valid, false).status)
        assertEquals(HttpStatusCode.BadRequest, submit("""{"enabled":true,"startMinute":1440,"endMinute":420}""", true).status)
        assertEquals(HttpStatusCode.BadRequest, submit("""{"enabled":true,"startMinute":420,"endMinute":420}""", true).status)
        assertEquals(0, control.scheduleUpdates)

        val saved = submit(valid, true)
        assertEquals(HttpStatusCode.OK, saved.status)
        assertEquals(ScheduleDto(true, 1380, 420, true), json.decodeFromString<ScheduleDto>(saved.bodyAsText()))
        assertEquals(1, control.scheduleUpdates)
    }

    private class FakeControl : WebControl {
        var statusCalls = 0
        var startCalls = 0
        var stopCalls = 0
        var testCalls = 0
        var scheduleUpdates = 0

        @Volatile
        var startResult = StartResult.STARTED

        @Volatile
        var blocked = false

        override fun status(): StatusDto {
            statusCalls++
            return StatusDto(
                phase = "RECORDING",
                recording = true,
                mode = "video",
                segmentDurationSec = 900,
                noiseThresholdDbFs = -35,
                blockedBySystem = blocked,
                storage = StorageDto(1, 2, 3, 4, 0, 1),
                battery = BatteryDto(80, true, true, false),
                server = ServerDto("http://192.168.1.45:8080", 8080, false),
                ntfy = NtfyDto(false, false, "high", 3, false, 22, 9),
                device = DeviceDto("Pixel 5", "14", 34),
                timeZoneOffsetMinutes = 180,
                serverTime = 123L,
            )
        }

        override fun startRecording(): StartResult {
            startCalls++
            return startResult
        }

        override fun stopRecording(): Boolean {
            stopCalls++
            return true
        }

        override fun updateSchedule(schedule: RecordingSchedule): ScheduleDto {
            scheduleUpdates++
            return ScheduleDto(schedule.enabled, schedule.startMinute, schedule.endMinute, true)
        }

        override fun sendTestNotification(): Boolean {
            testCalls++
            return true
        }
    }

    private companion object {
        const val NAME = "REC_2026-01-06_10-00-00.mp4"
    }
}
