package com.nightwatch.noise.ntfy

import com.nightwatch.noise.util.interfaceText
import android.util.Log
import com.nightwatch.noise.core.NtfyState
import com.nightwatch.noise.core.RecorderHub
import com.nightwatch.noise.core.Settings
import com.nightwatch.noise.util.Fmt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.SecureRandom
import java.util.Calendar
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Отправка push-уведомлений в ntfy.sh (или собственный ntfy-сервер).
 *
 * Сообщения публикуются в JSON-формате ntfy (`POST https://ntfy.sh/`, топик передаётся в поле `topic`):
 * это эквивалент заголовков Title / Priority / Tags / Click / Actions, но без проблем с не-ASCII —
 * кириллический заголовок и подпись кнопки не нужно кодировать в RFC 2047.
 *
 * Защита от спама: не чаще одного push в [Settings.ntfyCooldownMinutes]; расписание (например, только
 * ночью с 22:00 до 09:00) включается отдельно. Локальный лог пиков ведётся без этих ограничений.
 */
class NtfyNotifier(
    private val hub: RecorderHub,
    private val scope: CoroutineScope,
    private val client: OkHttpClient = defaultClient(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Время постановки в очередь последнего push (мс). Антиспам считается от него, а не от фактической отправки. */
    private val lastQueuedAt = AtomicLong(0L)
    private val json = Json { encodeDefaults = true; explicitNulls = false }

    /**
     * Вызывается из аудиопотока в начале каждого превышения порога.
     * @return true, если push поставлен в очередь (не сработали ни антиспам, ни расписание).
     */
    fun onNoise(levelDb: Float, timeMs: Long, fileName: String?, settings: Settings, clickUrl: String?): Boolean {
        if (!settings.ntfyEnabled || !settings.ntfyTopicValid) return false
        val now = clock()
        if (!withinSchedule(now, settings)) return false
        val cooldownMs = settings.ntfyCooldownMinutes * 60_000L
        while (true) {
            val last = lastQueuedAt.get()
            if (last != 0L && now - last < cooldownMs) return false
            if (lastQueuedAt.compareAndSet(last, now)) break
        }

        val message = NtfyMessage(
            topic = settings.ntfyTopic.trim(),
            title = interfaceText("Nighttime noise detected (${Fmt.db(levelDb)})", "Обнаружен ночной шум (${Fmt.db(levelDb)})"),
            message = buildString {
                append(interfaceText("Time: ", "Время: ")).append(Fmt.dateTime(timeMs)).append('\n')
                append(interfaceText("Noise level: ", "Уровень шума: ")).append(Fmt.db(levelDb))
                append(interfaceText(" (threshold ", " (порог ")).append(Fmt.db(settings.noiseThresholdDb.toFloat())).append(")\n")
                append(interfaceText("File: ", "Файл: ")).append(fileName ?: "—")
            },
            priority = settings.ntfyPriority.value,
            tags = listOf("loud_sound", "warning"),
            click = clickUrl,
            actions = clickUrl?.let { listOf(NtfyAction(action = "view", label = interfaceText("Open web archive", "Открыть веб-архив"), url = it)) },
        )
        send(settings, message)
        return true
    }

    /** «Отправить тестовое уведомление» — игнорирует антиспам и расписание. */
    fun sendTest(settings: Settings, clickUrl: String?): Boolean {
        if (!settings.ntfyTopicValid) {
            hub.ntfy.update { it.copy(lastError = interfaceText("Enter a topic name", "Задайте имя топика")) }
            return false
        }
        val message = NtfyMessage(
            topic = settings.ntfyTopic.trim(),
            title = interfaceText("NightWatch: test notification", "NightWatch: тестовое уведомление"),
            message = buildString {
                append(interfaceText("If you can read this, push notifications are working.\n", "Если вы читаете это, push-уведомления настроены правильно.\n"))
                append(interfaceText("Server: ", "Сервер: ")).append(normalizeServerUrl(settings.ntfyServerUrl)).append('\n')
                append(interfaceText("Topic: ", "Топик: ")).append(settings.ntfyTopic.trim())
            },
            priority = settings.ntfyPriority.value,
            tags = listOf("white_check_mark"),
            click = clickUrl,
            actions = clickUrl?.let { listOf(NtfyAction(action = "view", label = interfaceText("Open web archive", "Открыть веб-архив"), url = it)) },
        )
        send(settings, message)
        return true
    }

    /** Оповещения о месте идут отдельно от пиков шума, в любое время суток. */
    fun onLowStorage(freeBytes: Long, settings: Settings, clickUrl: String?, onDelivery: (Boolean) -> Unit): Boolean {
        if (!settings.ntfyEnabled || !settings.ntfyTopicValid) return false
        val message = NtfyMessage(
            topic = settings.ntfyTopic.trim(),
            title = interfaceText("NightWatch: recording storage is low", "NightWatch: мало места для записей"),
            message = interfaceText("${Fmt.bytes(freeBytes)} free on the device storing the NightWatch archive.", "Свободно ${Fmt.bytes(freeBytes)} на накопителе с архивом NightWatch."),
            priority = settings.ntfyPriority.value,
            tags = listOf("warning"),
            click = clickUrl,
        )
        send(settings, message, onDelivery)
        return true
    }

    /** Сбрасывает антиспам (например, при смене настроек). */
    fun resetCooldown() {
        lastQueuedAt.set(0L)
    }

    /** Попадает ли время в окно отправки. Окно «22 → 9» означает с 22:00 до 09:00 через полночь. */
    fun withinSchedule(nowMs: Long, settings: Settings): Boolean {
        if (!settings.ntfyNightOnly) return true
        val start = settings.ntfyWindowStartHour
        val end = settings.ntfyWindowEndHour
        if (start == end) return true
        val hour = Calendar.getInstance().apply { timeInMillis = nowMs }.get(Calendar.HOUR_OF_DAY)
        return if (start < end) hour in start until end else hour >= start || hour < end
    }

    private fun send(settings: Settings, message: NtfyMessage, onDelivery: (Boolean) -> Unit = {}) {
        hub.ntfy.update { it.copy(sending = true, lastError = null) }
        scope.launch(Dispatchers.IO) {
            val error = runCatching { transmit(settings, message) }.exceptionOrNull()
            hub.ntfy.update { state ->
                if (error == null) {
                    Log.i(TAG, "ntfy push sent to ${settings.ntfyTopic}")
                    NtfyState(lastSuccessAt = clock())
                } else {
                    Log.w(TAG, "ntfy push failed: ${error.javaClass.simpleName}")
                    state.copy(sending = false, lastError = error.message ?: error.javaClass.simpleName)
                }
            }
            onDelivery(error == null)
        }
    }

    private fun transmit(settings: Settings, message: NtfyMessage) {
        val url = normalizeServerUrl(settings.ntfyServerUrl) + "/"
        val request = Request.Builder()
            .url(url)
            .post(json.encodeToString(message).toRequestBody(JSON_MEDIA_TYPE))
            .apply {
                val token = readAccessToken(settings.ntfyToken)
                if (token.isNotEmpty()) header("Authorization", "Bearer $token")
            }
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val detail = when (response.code) {
                    401 -> interfaceText("the server rejected the token. Enter a valid token from your account on this ntfy server", "сервер не принял токен. Вставьте действующий токен из аккаунта на этом сервере ntfy")
                    403 -> interfaceText("the account cannot publish to this topic. Check its name and permissions", "у аккаунта нет права отправлять сообщения в этот топик. Проверьте имя и права доступа")
                    else -> response.message
                }
                throw IOException("HTTP ${response.code} — $detail")
            }
        }
    }

    private fun readAccessToken(raw: String): String {
        val value = raw.trim().removeSurrounding("\"").removeSurrounding("'").trim()
        if (value.isEmpty()) return ""
        val token = value.replaceFirst(BEARER_PREFIX, "")
        if (!ACCESS_TOKEN.matches(token)) throw IOException(interfaceText("Enter the ntfy access token without spaces or line breaks.", "Вставьте токен доступа ntfy. В нём не должно быть пробелов или переносов строк"))
        return token
    }

    companion object {
        private const val TAG = "NightWatch/Ntfy"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val TOPIC_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"
        private val BEARER_PREFIX = Regex("^(?:Authorization\\s*:\\s*)?Bearer(?:\\s+|$)", RegexOption.IGNORE_CASE)
        private val ACCESS_TOKEN = Regex("[a-zA-Z0-9._~+/\\-]+=*")

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        /** `ntfy.sh` → `https://ntfy.sh`, `https://ntfy.sh/` → `https://ntfy.sh`. */
        fun normalizeServerUrl(raw: String): String {
            var url = raw.trim().trimEnd('/')
            if (url.isEmpty()) return "https://ntfy.sh"
            if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://$url"
            return url
        }

        /** Случайное имя топика: на публичном ntfy.sh топик и есть пароль, поэтому он не должен угадываться. */
        fun generateTopic(length: Int = 24): String {
            val random = SecureRandom()
            return buildString(length) {
                repeat(length) { append(TOPIC_ALPHABET[random.nextInt(TOPIC_ALPHABET.length)]) }
            }
        }
    }
}

@Serializable
private data class NtfyMessage(
    val topic: String,
    val title: String,
    val message: String,
    val priority: Int,
    val tags: List<String>,
    val click: String? = null,
    val actions: List<NtfyAction>? = null,
)

@Serializable
private data class NtfyAction(
    val action: String,
    val label: String,
    val url: String,
)
