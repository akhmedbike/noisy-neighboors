package com.nightwatch.noise.server

import com.nightwatch.noise.core.NoiseEventRecord
import com.nightwatch.noise.core.RecordingSchedule
import com.nightwatch.noise.storage.CircularStorageManager
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.http.content.LocalFileContent
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.partialcontent.PartialContent
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** Что веб-серверу нужно от приложения. Служба реализует [WebControl], тесты — подставку. */
class WebApiDeps(
    val storage: CircularStorageManager,
    val control: WebControl,
    val auth: WebAuth,
    val indexHtml: String,
)

/** Исход команды «записывать». */
enum class StartResult {
    /** Движок запущен или запускается. */
    STARTED,

    /** Нет разрешения на микрофон или камеру. */
    NO_PERMISSION,

    /** Android не даёт камеру и микрофон службе, запущенной из фона: запись отложена до команды из приложения или уведомления. */
    BLOCKED_BY_SYSTEM,

    SCHEDULE_ENABLED,

    /** Служба не ответила за отведённое время. */
    UNAVAILABLE,
}

interface WebControl {
    fun status(): StatusDto

    /** Запускает запись по команде из браузера и дожидается решения службы. */
    fun startRecording(): StartResult

    fun stopRecording(): Boolean

    fun updateSchedule(schedule: RecordingSchedule): ScheduleDto?

    /** @return false, если ntfy выключен или топик не задан. */
    fun sendTestNotification(): Boolean
}

val WebJson = Json {
    encodeDefaults = true
    explicitNulls = false
    ignoreUnknownKeys = true
}

/** Разметка REST API и раздача архива. Сам модуль не знает про Android — его можно тестировать на JVM. */
fun Application.installWebApi(deps: WebApiDeps) {
    install(ContentNegotiation) { json(WebJson) }
    // Range-запросы для respondFile: 206 Partial Content + Content-Range, без этого не работает перемотка
    install(PartialContent)

    routing {
        get("/") { call.respondHtml(deps) }
        get("/index.html") { call.respondHtml(deps) }
        get("/favicon.ico") { call.respond(HttpStatusCode.NoContent) }

        // ---------------------------------------------------------------- auth
        get("/api/auth") {
            call.respond(AuthStatusDto(pinRequired = deps.auth.enabled, authorized = deps.auth.isAuthorized(call)))
        }
        post("/api/login") {
            val body = runCatching { call.receive<LoginRequest>() }.getOrNull()
            val token = body?.let { deps.auth.login(it.pin) }
            if (token == null) {
                call.respond(HttpStatusCode.Unauthorized, ErrorResponse(call.webText("Incorrect PIN", "Неверный PIN")))
                return@post
            }
            call.response.headers.append(HttpHeaders.SetCookie, deps.auth.sessionCookie(token))
            call.respond(OkResponse(ok = true))
        }
        post("/api/logout") {
            deps.auth.logout(call)
            call.respond(OkResponse(ok = true))
        }

        // ---------------------------------------------------------------- статус и управление
        get("/api/status") {
            if (!call.requireAuth(deps)) return@get
            call.readStorage { deps.control.status() }?.let { call.respond(it) }
        }
        put("/api/schedule") {
            if (!call.requireAuth(deps)) return@put
            val request = runCatching { call.receive<ScheduleRequest>() }.getOrNull()
            val schedule = request?.let { RecordingSchedule(it.enabled, it.startMinute, it.endMinute) }
            if (schedule == null || !schedule.isValid()) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse(call.webText("Start and stop times must differ", "Укажите разное время начала и окончания")))
                return@put
            }
            val saved = call.readStorage { deps.control.updateSchedule(schedule) }
            if (saved == null) {
                if (!call.response.isCommitted) call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse(call.webText("Recording service did not respond", "Служба записи не ответила")))
            } else call.respond(saved)
        }
        post("/api/record/start") {
            if (!call.requireAuth(deps)) return@post
            // Браузеру нельзя отвечать «запущена», пока служба не решила, есть ли у неё право на камеру и микрофон
            when (call.readStorage { deps.control.startRecording() }) {
                StartResult.STARTED -> call.respond(OkResponse(true, call.webText("Recording started", "Запись запущена")))
                StartResult.SCHEDULE_ENABLED -> call.respond(HttpStatusCode.Conflict, ErrorResponse(call.webText("Turn off the recording schedule first", "Сначала отключите расписание записи")))
                StartResult.BLOCKED_BY_SYSTEM -> call.respond(
                    HttpStatusCode.Conflict,
                    ErrorResponse(
                        call.webText(
                            "Android blocked camera and microphone access. Open NightWatch on the recorder or tap Resume recording.",
                            "Запись отложена: Android не даёт камеру и микрофон в фоне. Откройте приложение на телефоне или нажмите «Продолжить запись».",
                        ),
                    ),
                )
                StartResult.NO_PERMISSION -> call.respond(
                    HttpStatusCode.Conflict,
                    ErrorResponse(call.webText("Could not start recording: permission is missing or the device is busy", "Не удалось запустить запись: нет разрешений или устройство занято")),
                )
                StartResult.UNAVAILABLE, null -> call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    ErrorResponse(call.webText("Recording service did not respond", "Служба записи не ответила")),
                )
            }
        }
        post("/api/record/stop") {
            if (!call.requireAuth(deps)) return@post
            val stopped = call.readStorage { deps.control.stopRecording() } ?: return@post
            if (stopped) call.respond(OkResponse(ok = true, message = call.webText("Recording stopped", "Запись остановлена")))
            else call.respond(HttpStatusCode.Conflict, ErrorResponse(call.webText("Turn off the recording schedule first", "Сначала отключите расписание записи")))
        }
        post("/api/ntfy/test") {
            if (!call.requireAuth(deps)) return@post
            val queued = call.readStorage { deps.control.sendTestNotification() } ?: return@post
            if (!queued) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse(call.webText("Enter a valid ntfy topic name", "Задайте имя топика ntfy — сейчас оно пустое или некорректное")))
            } else {
                call.respond(OkResponse(true, call.webText("ntfy test started", "Проверка ntfy запущена")))
            }
        }

        // ---------------------------------------------------------------- записи
        get("/api/recordings") {
            if (call.requireAuth(deps)) {
                call.readStorage { deps.storage.listRecordings().map { it.toDto() } }?.let { call.respond(it) }
            }
        }
        post("/api/recordings/delete") {
            if (!call.requireAuth(deps)) return@post
            val request = runCatching { call.receive<DeleteRequest>() }.getOrNull()
            if (request == null || request.names.isEmpty()) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse(call.webText("Select recordings", "Выберите записи")))
                return@post
            }
            val deleted = call.readStorage { deps.storage.deleteSelected(request.names) } ?: return@post
            call.respond(DeleteResult(deleted))
        }

        route("/api/recordings/{name}") {
            get("/events") {
                if (!call.requireAuth(deps)) return@get
                val name = call.parameters["name"].orEmpty()
                val events = call.readStorage { deps.storage.listNoiseEvents(name) } ?: return@get
                call.respond(events.map { it.toDto() })
            }
            post("/lock") {
                if (!call.requireAuth(deps)) return@post
                val name = call.parameters["name"].orEmpty()
                val request = runCatching { call.receive<LockRequest>() }.getOrNull()
                if (request == null) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse(call.webText("Send a Boolean locked field", "Укажите логическое поле locked")))
                    return@post
                }
                val exists = call.readStorage { deps.storage.resolveFile(name) != null } ?: return@post
                if (!exists) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse(call.webText("Recording not found", "Запись не найдена")))
                    return@post
                }
                call.readStorage { deps.storage.setLocked(name, request.locked) } ?: return@post
                call.respond(OkResponse(true, if (request.locked) call.webText("Recording protected", "Запись защищена от перезаписи") else call.webText("Recording unprotected", "Защита снята")))
            }
            post("/delete") {
                if (!call.requireAuth(deps)) return@post
                val name = call.parameters["name"].orEmpty()
                val exists = call.readStorage { deps.storage.resolveFile(name) != null } ?: return@post
                if (!exists) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse(call.webText("Recording not found", "Запись не найдена")))
                    return@post
                }
                val deleted = call.readStorage { deps.storage.delete(name) } ?: return@post
                if (!deleted) {
                    call.respond(HttpStatusCode.Conflict, ErrorResponse(call.webText("Recording is still in progress", "Файл ещё записывается")))
                } else {
                    call.respond(OkResponse(true, call.webText("Recording deleted", "Запись удалена")))
                }
            }
        }

        // ---------------------------------------------------------------- медиа (поддержка Range для перемотки)
        get("/recordings/{name}") { call.serveMedia(deps, download = false) }
        get("/recordings/{name}/download") { call.serveMedia(deps, download = true) }
    }
}

private val HTML_UTF8 = ContentType.parse("text/html; charset=utf-8")

private suspend fun ApplicationCall.respondHtml(deps: WebApiDeps) {
    respondText(deps.indexHtml, HTML_UTF8)
}

/** Отвечает 401 и возвращает false, если запрос не авторизован. */
private suspend fun ApplicationCall.requireAuth(deps: WebApiDeps): Boolean {
    if (deps.auth.isAuthorized(this)) return true
    respond(HttpStatusCode.Unauthorized, ErrorResponse(webText("PIN required", "Требуется PIN")))
    return false
}

/**
 * Файлы и SQLite — блокирующие операции; выполняем их на пуле IO, а не в потоках сетевого движка.
 * При ошибке отвечает 500 с JSON-телом и возвращает null (маршрут просто завершается).
 */
private suspend fun <T> ApplicationCall.readStorage(block: () -> T): T? = try {
    withContext(Dispatchers.IO) { block() }
} catch (t: Throwable) {
    respond(HttpStatusCode.InternalServerError, ErrorResponse(t.message ?: t.javaClass.simpleName))
    null
}

private fun NoiseEventRecord.toDto() = NoiseEventDto(
    startedAt = startedAt,
    peakAt = peakAt,
    peakDb = peakDb,
    durationMs = durationMs,
    notified = notified,
)

/**
 * Отдаёт файл записи. Заголовок `Range` обрабатывает плагин PartialContent: браузер получает
 * `206 Partial Content` + `Content-Range` и мотает таймлайн, не скачивая файл целиком.
 */
private suspend fun ApplicationCall.serveMedia(deps: WebApiDeps, download: Boolean) {
    if (!requireAuth(deps)) return
    val name = parameters["name"].orEmpty()
    val file = withContext(Dispatchers.IO) { deps.storage.resolveFile(name) }
    if (file == null) {
        respond(HttpStatusCode.NotFound, ErrorResponse(webText("Recording not found", "Запись не найдена")))
        return
    }
    val contentType = deps.storage.kindOf(name)?.contentType ?: "application/octet-stream"
    response.header(HttpHeaders.ContentDisposition, "${if (download) "attachment" else "inline"}; filename=\"$name\"")
    response.header(HttpHeaders.CacheControl, "no-store")
    // Тип задаем явно: .m4a должен уходить как audio/mp4, чтобы браузер выбрал плеер
    respond(LocalFileContent(file, ContentType.parse(contentType)))
}


private fun ApplicationCall.webText(english: String, russian: String): String {
    val language = request.headers[HttpHeaders.AcceptLanguage]?.substringBefore(',')?.substringBefore(';')?.trim()?.substringBefore('-')
    return if (language.equals("ru", ignoreCase = true)) russian else english
}
