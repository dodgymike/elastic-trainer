package com.elasticninja.trainer.account

import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What one backend call gave back (docs/backend-api.md sections 2 and 6). */
sealed interface ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>
    /** An HTTP error with the contract's `{ "error", "message" }` shape when the body has it. */
    data class Failed(
        val status: Int,
        val error: String? = null,
        val message: String? = null,
        /** From Retry-After on a 503 (the backend waking up), else null. */
        val retryAfterMs: Long? = null,
    ) : ApiResult<Nothing> {
        /** The contract's account-gone signal: exactly 401 with `account_gone`; never a 404 or a bare 401. */
        val accountGone: Boolean get() = status == 401 && error == AuthApi.ACCOUNT_GONE
    }
    /**
     * 429; [retryAfterMs] from Retry-After (seconds or an HTTP date), null if missing or unreadable. [network]: a 403
     * without the contract's `error` field, the CDN's per-address limit (D53, ET-99); handled as 429 with no Retry-After.
     */
    data class RateLimited(val retryAfterMs: Long?, val network: Boolean = false) : ApiResult<Nothing>
    /** No reply (network down, timeout, reply lost). Only the exception type is kept. */
    data class NoReply(val cause: String) : ApiResult<Nothing>
}

data class Nonce(val nonce: String, val expiresInSeconds: Long)

/** A token pair. [userId] comes with sign-in; a refresh reply may leave it out. */
data class TokenPair(val accessToken: String, val accessTokenExpiresInSeconds: Long, val refreshToken: String, val userId: String?) {
    override fun toString() = "TokenPair(userId=$userId)"
}

/**
 * The auth endpoints. Replies are parsed into the few fields the app keeps; anything else in them (an email,
 * a name) is ignored and never stored. Bodies and tokens are never logged.
 */
class AuthApi(private val http: HttpTransport, private val nowMs: () -> Long) {
    suspend fun nonce(): ApiResult<Nonce> = call(HttpRequest("POST", "/v1/auth/nonce")) { body ->
        val r = json.decodeFromString<NonceReply>(body)
        if (r.nonce.isBlank() || r.nonce.length > MAX_TOKEN || r.expiresIn <= 0) null else Nonce(r.nonce, r.expiresIn)
    }

    suspend fun google(idToken: String): ApiResult<TokenPair> =
        call(HttpRequest("POST", "/v1/auth/google", json.encodeToString(GoogleBody.serializer(), GoogleBody(idToken)))) { pair(it, needUser = true) }

    suspend fun refresh(refreshToken: String): ApiResult<TokenPair> =
        call(HttpRequest("POST", "/v1/auth/refresh", json.encodeToString(RefreshBody.serializer(), RefreshBody(refreshToken)))) { pair(it, needUser = false) }

    suspend fun logout(refreshToken: String): ApiResult<Unit> =
        call(HttpRequest("POST", "/v1/auth/logout", json.encodeToString(RefreshBody.serializer(), RefreshBody(refreshToken)))) { }

    suspend fun deleteMe(accessToken: String): ApiResult<Unit> = call(HttpRequest("DELETE", "/v1/me", bearer = accessToken)) { }

    private fun pair(body: String, needUser: Boolean): TokenPair? {
        val r = json.decodeFromString<PairReply>(body)
        val ok = validToken(r.accessToken) && validToken(r.refreshToken) && r.accessTokenExpiresIn > 0 &&
            (r.userId?.let(::validUserId) ?: !needUser)
        return if (ok) TokenPair(r.accessToken, r.accessTokenExpiresIn, r.refreshToken, r.userId) else null
    }

    /** Sends [request]; a 2xx whose body [parse] rejects (null or throws) is a Failed with "bad_reply". */
    private suspend fun <T> call(request: HttpRequest, parse: (String) -> T?): ApiResult<T> {
        val response = try {
            http.send(request)
        } catch (e: IOException) {
            return ApiResult.NoReply(e.javaClass.simpleName)
        }
        return when (response.code) {
            in 200..299 -> runCatching { parse(response.body) }.getOrNull()?.let { ApiResult.Ok(it) }
                ?: ApiResult.Failed(response.code, BAD_REPLY)
            429 -> ApiResult.RateLimited(retryAfterMs(response.retryAfter, nowMs()))
            else -> {
                val e = runCatching { json.decodeFromString<ErrorReply>(response.body) }.getOrNull()
                if (cdnLimited(response.code, e?.error)) return ApiResult.RateLimited(null, network = true)
                val retry = if (response.code == 503) retryAfterMs(response.retryAfter, nowMs()) else null
                ApiResult.Failed(response.code, e?.error?.take(64), e?.message?.take(200), retry)
            }
        }
    }

    @Serializable private data class NonceReply(val nonce: String, val expiresIn: Long)
    @Serializable private data class GoogleBody(val idToken: String)
    @Serializable private data class RefreshBody(val refreshToken: String)
    @Serializable private data class PairReply(
        val accessToken: String,
        val accessTokenExpiresIn: Long,
        val refreshToken: String,
        val userId: String? = null,
    )
    @Serializable private data class ErrorReply(val error: String? = null, @SerialName("message") val message: String? = null)

    companion object {
        const val BAD_REPLY = "bad_reply"
        const val ACCOUNT_GONE = "account_gone"
        const val MAX_TOKEN = 4096
        private const val MAX_RETRY_MS = 24 * 3600 * 1000L
        private val USER_ID = Regex("[A-Za-z0-9._:-]{1,64}")
        internal val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

        /** The CDN's per-address limit: a 403 whose JSON `error` is missing, null, not a string or blank (D53, ET-99). */
        fun cdnLimited(status: Int, errorCode: String?) = status == 403 && errorCode.isNullOrBlank()

        fun validToken(t: String) = t.isNotBlank() && t.length <= MAX_TOKEN && t.none { it.isWhitespace() || it.isISOControl() }
        fun validUserId(id: String) = USER_ID.matches(id)

        /** Retry-After as delta-seconds or an HTTP date, in ms from [nowMs], capped at a day; null if unreadable. */
        fun retryAfterMs(header: String?, nowMs: Long): Long? {
            val h = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            h.toLongOrNull()?.let { return if (it < 0) null else minOf(it, MAX_RETRY_MS / 1000) * 1000 }
            val at = httpDateMs(h) ?: return null
            return (at - nowMs).coerceIn(0, MAX_RETRY_MS)
        }

        /** An RFC 1123 HTTP date (e.g. the Date header) in epoch ms; null if missing or unreadable. */
        fun httpDateMs(header: String?): Long? {
            val h = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return runCatching { ZonedDateTime.parse(h, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
        }
    }
}
