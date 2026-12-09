package com.nightwatch.noise.ntfy

import com.nightwatch.noise.core.NtfyPriority
import com.nightwatch.noise.core.NtfyState
import com.nightwatch.noise.core.RecorderHub
import com.nightwatch.noise.core.Settings
import com.nightwatch.noise.util.interfaceText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Проверяет формат запросов к ntfy на локальной HTTP-заглушке (без выхода в интернет). */
class NtfyNotifierTest {
    private class Captured(val path: String, val headers: Headers, val body: String)

    private lateinit var server: MockWebServer
    private val captured = CopyOnWriteArrayList<Captured>()
    private val hub = RecorderHub()
    private var nowMs = atHour(23, 15, 0)
    private lateinit var scope: CoroutineScope
    private lateinit var notifier: NtfyNotifier
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                captured += Captured(path, request.headers, request.body.readUtf8())
                // JSON-публикация обрабатывается только на корневом URL сервера.
                if (request.method != "POST" || path !in setOf("/", "/push/")) {
                    return MockResponse().setResponseCode(404)
                }
                // Заглушка ведёт себя как ntfy с приватным топиком: без правильного токена — 401
                val status = when (request.getHeader("Authorization")) {
                    "Bearer tk_secret" -> 200
                    "Bearer tk_readonly" -> 403
                    else -> 401
                }
                return MockResponse()
                    .setResponseCode(status)
                    .setBody(if (status == 200) "ok" else "denied")
            }
        }
        server.start()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        notifier = NtfyNotifier(hub, scope, clock = { nowMs })
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.shutdown()
    }

    private fun settings(
        topic: String = "test-topic-123",
        token: String = "tk_secret",
        priority: NtfyPriority = NtfyPriority.URGENT,
        cooldownMinutes: Int = 3,
        nightOnly: Boolean = false,
        startHour: Int = 22,
        endHour: Int = 9,
        enabled: Boolean = true,
    ) = Settings(
        ntfyEnabled = enabled,
        ntfyServerUrl = server.url("/").toString(),
        ntfyTopic = topic,
        ntfyToken = token,
        ntfyPriority = priority,
        ntfyCooldownMinutes = cooldownMinutes,
        ntfyNightOnly = nightOnly,
        ntfyWindowStartHour = startHour,
        ntfyWindowEndHour = endHour,
        noiseThresholdDb = -35,
    )

    /** Ждёт, пока push дойдёт до заглушки и корутина отправки завершится. */
    private fun awaitDelivered(expectedCount: Int): NtfyState {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            val state = hub.ntfy.value
            if (captured.size >= expectedCount && !state.sending) return state
            Thread.sleep(20)
        }
        throw AssertionError("ntfy push was not delivered: got ${captured.size}, expected $expectedCount")
    }

    @Test
    fun noisePushCarriesTopicTitlePriorityTagsClickAndActions() {
        val url = "http://192.168.1.45:8080"
        assertTrue(notifier.onNoise(-17.4f, nowMs, "REC_2026-01-06_23-10-00.mp4", settings(), url))

        val state = awaitDelivered(1)
        assertNull(state.lastError)
        assertEquals(nowMs, state.lastSuccessAt)

        val request = captured.single()
        assertEquals("/", request.path)
        assertEquals("application/json; charset=utf-8", request.headers["Content-Type"])
        assertEquals("Bearer tk_secret", request.headers["Authorization"])

        val body = json.parseToJsonElement(request.body).jsonObject
        assertEquals("test-topic-123", body.getValue("topic").jsonPrimitive.content)
        assertEquals(interfaceText("Nighttime noise detected (−17.4 dBFS)", "Обнаружен ночной шум (−17.4 dBFS)"), body.getValue("title").jsonPrimitive.content)
        assertEquals("5", body.getValue("priority").jsonPrimitive.content) // urgent
        assertEquals("loud_sound, warning", body.getValue("tags").jsonArray.joinToString { it.jsonPrimitive.content })
        assertEquals(url, body.getValue("click").jsonPrimitive.content)

        val action = body.getValue("actions").jsonArray.single().jsonObject
        assertEquals("view", action.getValue("action").jsonPrimitive.content)
        assertEquals(interfaceText("Open web archive", "Открыть веб-архив"), action.getValue("label").jsonPrimitive.content)
        assertEquals(url, action.getValue("url").jsonPrimitive.content)

        val message = body.getValue("message").jsonPrimitive.content
        assertTrue(message, message.contains("23:15:00")) // время срабатывания
        assertTrue(message, message.contains("−17.4 dBFS"))
        assertTrue(message, message.contains("REC_2026-01-06_23-10-00.mp4"))
    }

    @Test
    fun pushOmitsClickAndActionsWithoutNetworkAddress() {
        assertTrue(notifier.onNoise(-20f, nowMs, null, settings(priority = NtfyPriority.HIGH), null))
        awaitDelivered(1)
        val body = json.parseToJsonElement(captured.single().body).jsonObject
        assertFalse(body.containsKey("click"))
        assertFalse(body.containsKey("actions"))
        assertEquals("4", body.getValue("priority").jsonPrimitive.content) // high
    }

    @Test
    fun cooldownSuppressesPushesButNotForever() {
        val s = settings(cooldownMinutes = 3)
        assertTrue(notifier.onNoise(-20f, nowMs, null, s, null))
        nowMs += 60_000
        assertFalse("push inside cooldown must be dropped", notifier.onNoise(-25f, nowMs, null, s, null))
        nowMs += 60_000
        assertFalse(notifier.onNoise(-25f, nowMs, null, s, null))
        nowMs += 60_001
        assertTrue(notifier.onNoise(-25f, nowMs, null, s, null))
        awaitDelivered(2)
        assertEquals(2, captured.size)
    }

    @Test
    fun cooldownResetsOnDemand() {
        val s = settings()
        assertTrue(notifier.onNoise(-20f, nowMs, null, s, null))
        assertFalse(notifier.onNoise(-20f, nowMs + 1000, null, s, null))
        notifier.resetCooldown()
        assertTrue(notifier.onNoise(-20f, nowMs + 2000, null, s, null))
        awaitDelivered(2)
    }

    @Test
    fun nightScheduleWrapsMidnight() {
        val s = settings(nightOnly = true, startHour = 22, endHour = 9)
        assertTrue(notifier.withinSchedule(atHour(22, 0, 0), s))
        assertTrue(notifier.withinSchedule(atHour(23, 59, 59), s))
        assertTrue(notifier.withinSchedule(atHour(3, 0, 0), s))
        assertFalse(notifier.withinSchedule(atHour(9, 0, 0), s))
        assertFalse(notifier.withinSchedule(atHour(12, 30, 0), s))
        assertFalse(notifier.withinSchedule(atHour(21, 59, 59), s))

        val day = settings(nightOnly = true, startHour = 9, endHour = 18)
        assertTrue(notifier.withinSchedule(atHour(12, 0, 0), day))
        assertFalse(notifier.withinSchedule(atHour(23, 0, 0), day))

        assertTrue(notifier.withinSchedule(atHour(12, 0, 0), settings())) // без фильтра — круглосуточно
    }

    @Test
    fun nightScheduleIsAppliedToRealSends() {
        val s = settings(nightOnly = true)
        nowMs = atHour(14, 0, 0)
        assertFalse("днём пики не шлются", notifier.onNoise(-20f, nowMs, null, s, null))
        nowMs = atHour(2, 0, 0)
        assertTrue(notifier.onNoise(-20f, nowMs, null, s, null))
        awaitDelivered(1)
    }

    @Test
    fun lowStoragePushIgnoresNoiseScheduleAndReportsDelivery() {
        val configured = settings(nightOnly = true)
        assertTrue(notifier.onNoise(-20f, nowMs, null, configured, null))
        awaitDelivered(1)
        nowMs = atHour(14, 0, 0)

        val delivered = CompletableFuture<Boolean>()
        assertFalse(notifier.onLowStorage(2L shl 30, configured.copy(ntfyEnabled = false), null) {})
        assertTrue(notifier.onLowStorage(2L shl 30, configured, null) { delivered.complete(it) })
        assertTrue(delivered.get(10, TimeUnit.SECONDS))
        val request = captured.last()
        assertEquals("/", request.path)
        val message = json.parseToJsonElement(request.body).jsonObject
        assertEquals(configured.ntfyTopic, message.getValue("topic").jsonPrimitive.content)
        assertEquals(interfaceText("NightWatch: recording storage is low", "NightWatch: мало места для записей"), message.getValue("title").jsonPrimitive.content)
        assertTrue(message.getValue("message").jsonPrimitive.content.contains(interfaceText("2.0 GB", "2.0 ГБ")))

        val failed = CompletableFuture<Boolean>()
        assertTrue(notifier.onLowStorage(1L shl 30, configured.copy(ntfyToken = "wrong"), null) { failed.complete(it) })
        assertFalse(failed.get(10, TimeUnit.SECONDS))
        assertTrue(hub.ntfy.value.lastError.orEmpty().contains("401"))
    }

    @Test
    fun jsonPublishingPreservesServerPathPrefix() {
        val configured = settings().copy(ntfyServerUrl = server.url("/push/").toString())
        assertTrue(notifier.sendTest(configured, null))
        assertNull(awaitDelivered(1).lastError)
        assertEquals("/push/", captured.single().path)
    }

    @Test
    fun disabledOrMisconfiguredNtfySendsNothing() {
        assertFalse(notifier.onNoise(-20f, nowMs, null, settings(enabled = false), null))
        assertFalse(notifier.onNoise(-20f, nowMs, null, settings(topic = ""), null))
        assertFalse(notifier.onNoise(-20f, nowMs, null, settings(topic = "недопустимый топик!"), null))
        Thread.sleep(150)
        assertTrue(captured.isEmpty())
    }

    @Test
    fun tokenIsOptional() {
        notifier.onNoise(-20f, nowMs, null, settings(token = "", priority = NtfyPriority.DEFAULT), "http://10.0.0.2:8080")
        awaitDelivered(1)
        assertNull(captured.single().headers["Authorization"])
        // Заглушка отвечает 401 без токена — приложение должно показать ошибку, а не молчать
        assertTrue(hub.ntfy.value.lastError.orEmpty().contains("401"))
    }

    @Test
    fun httpErrorsSurfaceInState() {
        notifier.onNoise(-20f, nowMs, null, settings(token = "wrong"), null)
        val state = awaitDelivered(1)
        assertTrue(state.lastError.orEmpty(), state.lastError.orEmpty().contains("HTTP 401"))
        assertTrue(state.lastError.orEmpty().contains(interfaceText("on this ntfy server", "на этом сервере ntfy")))
        assertNull(state.lastSuccessAt)
    }

    @Test
    fun pastedAuthorizationHeaderUsesOneBearerPrefix() {
        assertTrue(notifier.sendTest(settings(token = "  Authorization: bEaReR tk_secret\n"), null))
        assertNull(awaitDelivered(1).lastError)
        assertEquals("Bearer tk_secret", captured.single().headers["Authorization"])
    }

    @Test
    fun topicPermissionErrorExplainsTheMissingPublishAccess() {
        assertTrue(notifier.sendTest(settings(token = "tk_readonly"), null))
        val error = awaitDelivered(1).lastError.orEmpty()
        assertTrue(error.contains("HTTP 403"))
        assertTrue(error.contains(interfaceText("cannot publish to this topic", "нет права отправлять сообщения в этот топик")))
    }

    @Test
    fun testNotificationIgnoresCooldownAndSchedule() {
        val s = settings(nightOnly = true)
        nowMs = atHour(14, 0, 0)
        assertFalse("днём пики не шлются", notifier.onNoise(-20f, nowMs, null, s, null))
        assertTrue(notifier.sendTest(s, "http://192.168.1.45:8080"))
        awaitDelivered(1)

        val body = json.parseToJsonElement(captured.single().body).jsonObject
        assertEquals(interfaceText("NightWatch: test notification", "NightWatch: тестовое уведомление"), body.getValue("title").jsonPrimitive.content)
        assertEquals("5", body.getValue("priority").jsonPrimitive.content)
        assertFalse(notifier.sendTest(settings(topic = "bad topic"), null))
        assertTrue(hub.ntfy.value.lastError.orEmpty().isNotEmpty())
    }

    @Test
    fun serverUrlNormalizationAndTopicGeneration() {
        assertEquals("https://ntfy.sh", NtfyNotifier.normalizeServerUrl("ntfy.sh"))
        assertEquals("https://ntfy.sh", NtfyNotifier.normalizeServerUrl(" https://ntfy.sh/ "))
        assertEquals("https://ntfy.sh", NtfyNotifier.normalizeServerUrl(""))
        assertEquals("http://192.168.1.10:2586", NtfyNotifier.normalizeServerUrl("http://192.168.1.10:2586/"))
        val topic = NtfyNotifier.generateTopic()
        assertEquals(24, topic.length)
        assertTrue(topic, topic.all { it.isLetterOrDigit() })
        assertTrue(Settings(ntfyTopic = topic).ntfyTopicValid)
    }

    private companion object {
        fun atHour(hour: Int, minute: Int, second: Int): Long = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, second)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }
}
