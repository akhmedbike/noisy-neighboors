package com.nightwatch.noise.server

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Доступ к веб-архиву.
 *
 * Если PIN не задан — архив открыт внутри сети. Если задан, работает любой из двух способов:
 *  - **PIN-сессия**: браузер один раз присылает PIN на `/api/login` и получает HttpOnly-cookie.
 *    Нужна потому, что `<video>`/`<audio>` не умеют добавлять свои заголовки к запросам медиа.
 *  - **Basic Auth** с любым именем пользователя и PIN в роли пароля — для curl, плееров и ПК-клиентов.
 */
class WebAuth(private val pinProvider: () -> String) {
    private val sessions: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val random = SecureRandom()

    val enabled: Boolean get() = pinProvider().isNotBlank()

    /** @return токен сессии либо null при неверном PIN. */
    fun login(pin: String): String? {
        val expected = pinProvider()
        if (expected.isBlank() || !MessageDigest.isEqual(expected.toByteArray(), pin.toByteArray())) return null
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        sessions.add(token)
        return token
    }

    fun logout(call: ApplicationCall) {
        sessionToken(call)?.let { sessions.remove(it) }
        call.response.headers.append(HttpHeaders.SetCookie, expiredCookie())
    }

    fun isAuthorized(call: ApplicationCall): Boolean {
        if (!enabled) return true
        if (sessionToken(call)?.let { it in sessions } == true) return true
        val header = call.request.headers[HttpHeaders.Authorization] ?: return false
        return matchesBasic(header, pinProvider())
    }

    /** Заголовок Set-Cookie для новой сессии. */
    fun sessionCookie(token: String): String =
        "$COOKIE_NAME=$token; Path=/; Max-Age=$SESSION_MAX_AGE_SEC; HttpOnly; SameSite=Strict"

    private fun expiredCookie(): String = "$COOKIE_NAME=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict"

    /** Достаёт токен сессии из Cookie — делаем руками, чтобы не зависеть от API cookie в конкретной версии Ktor. */
    private fun sessionToken(call: ApplicationCall): String? {
        val header = call.request.headers[HttpHeaders.Cookie] ?: return null
        for (part in header.split(';')) {
            val pair = part.trim().split('=', limit = 2)
            if (pair.size == 2 && pair[0] == COOKIE_NAME) return pair[1].takeIf { it.isNotEmpty() }
        }
        return null
    }

    /** Закрывает все сессии (вызывается при смене PIN). */
    fun resetSessions() = sessions.clear()

    private fun matchesBasic(header: String, pin: String): Boolean {
        val scheme = header.substringBefore(' ', "").trim()
        if (!scheme.equals("Basic", ignoreCase = true)) return false
        val decoded = try {
            String(Base64.getDecoder().decode(header.substringAfter(' ').trim()), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val password = decoded.substringAfter(':', missingDelimiterValue = "")
        return MessageDigest.isEqual(pin.toByteArray(), password.toByteArray())
    }

    companion object {
        const val COOKIE_NAME = "nw_session"
        const val SESSION_MAX_AGE_SEC = 60 * 60 * 24 * 30
    }
}
