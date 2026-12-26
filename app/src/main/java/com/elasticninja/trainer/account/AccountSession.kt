package com.elasticninja.trainer.account

import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface AccountState {
    data object Loading : AccountState
    data object SignedOut : AccountState
    data class SignedIn(val userId: String) : AccountState
}

/** How a user action ended, for the Settings message. */
sealed interface AccountOutcome {
    data object Done : AccountOutcome
    data object Cancelled : AccountOutcome
    /** No Google account to pick, or Credential Manager could not run. */
    data object GoogleUnavailable : AccountOutcome
    data object Offline : AccountOutcome
    data class RateLimited(val retryAfterMs: Long?) : AccountOutcome
    /** The backend refused the session, so the phone is signed out now. */
    data object SessionEnded : AccountOutcome
    data class Failed(val status: Int?) : AccountOutcome
}

/** Thrown by the ID-token source; [cancelled] when the user closed the account picker. */
class IdTokenException(val cancelled: Boolean) : Exception()

/** An access token for one call, or why there is none. */
sealed interface TokenResult {
    data class Token(val value: String) : TokenResult
    data object SignedOut : TokenResult
    data class Unavailable(val outcome: AccountOutcome) : TokenResult
}

/**
 * The signed-in session (docs/backend-api.md section 2). The access token lives in memory only; the refresh
 * token and user id go through [store]. One refresh at a time ([mutex]); a rotated refresh token is saved
 * durably before its access token is used. Time is injected; no Android imports.
 */
class AccountSession(
    private val api: AuthApi,
    private val store: TokenStore,
    private val events: AccountEvents,
    private val nowMs: () -> Long,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val log: (String) -> Unit = {},
) {
    private val _state = MutableStateFlow<AccountState>(AccountState.Loading)
    val state: StateFlow<AccountState> = _state

    private val mutex = Mutex()
    private var account: StoredAccount? = null
    private var access: Access? = null

    private class Access(val token: String, val expiresAtMs: Long)

    /** Reads the saved session once at start. */
    suspend fun load() = mutex.withLock {
        if (_state.value != AccountState.Loading) return@withLock
        account = withContext(io) { runCatching { store.load() }.getOrNull() }
        _state.value = account?.let { AccountState.SignedIn(it.userId) } ?: AccountState.SignedOut
    }

    /**
     * Gets a nonce, asks [idTokens] for a Google ID token bound to it (only the token is used), and trades it for
     * the backend's tokens. A lost reply simply fails; the next try uses a new nonce.
     */
    suspend fun signIn(idTokens: suspend (nonce: String) -> String): AccountOutcome {
        load()
        if (_state.value is AccountState.SignedIn) return AccountOutcome.Done
        val nonce = when (val n = api.nonce()) {
            is ApiResult.Ok -> n.value.nonce
            else -> return outcome(n)
        }
        val idToken = try {
            idTokens(nonce)
        } catch (e: IdTokenException) {
            return if (e.cancelled) AccountOutcome.Cancelled else AccountOutcome.GoogleUnavailable
        }
        return mutex.withLock {
            if (_state.value is AccountState.SignedIn) return@withLock AccountOutcome.Done
            val pair = when (val r = api.google(idToken)) {
                is ApiResult.Ok -> r.value
                else -> return@withLock outcome(r)
            }
            val saved = StoredAccount(pair.userId!!, pair.refreshToken)
            if (!save(saved)) {
                api.logout(pair.refreshToken) // best effort: a session the phone could not keep should not linger
                return@withLock AccountOutcome.Failed(null)
            }
            account = saved
            access = Access(pair.accessToken, expiry(pair))
            _state.value = AccountState.SignedIn(saved.userId)
            events.signedIn(saved.userId)
            AccountOutcome.Done
        }
    }

    /** A usable access token, refreshing first if it is missing or about to expire. */
    suspend fun accessToken(): TokenResult {
        load()
        access?.takeIf { fresh(it) }?.let { return TokenResult.Token(it.token) }
        return refresh(stale = access?.token)
    }

    /**
     * Calls [block] with an access token; on a 401 refreshes once and retries (section 2). A refresh that the
     * backend refuses signs the phone out and gives a 401 Failed.
     */
    suspend fun <T> authorized(block: suspend (accessToken: String) -> ApiResult<T>): ApiResult<T> {
        val first = when (val t = accessToken()) {
            is TokenResult.Token -> t.value
            else -> return t.asApi()
        }
        val r = block(first)
        if (r !is ApiResult.Failed || r.status != 401) return r
        return when (val t = refresh(stale = first)) {
            is TokenResult.Token -> block(t.value)
            else -> t.asApi()
        }
    }

    /** Ends the session on the backend (best effort) and here. */
    suspend fun signOut(): AccountOutcome = mutex.withLock {
        val a = account ?: return@withLock AccountOutcome.Done
        api.logout(a.refreshToken)
        endLocally(a, events::signedOut)
    }

    /** DELETE /v1/me. On 204 the phone is signed out and [AccountEvents.accountDeleted] fires; 404 means already gone. */
    suspend fun deleteAccount(): AccountOutcome {
        val userId = (account ?: return AccountOutcome.SessionEnded).userId
        val r = authorized { api.deleteMe(it) }
        return mutex.withLock {
            val a = account?.takeIf { it.userId == userId }
            when {
                r is ApiResult.Ok -> a?.let { endLocally(it, events::accountDeleted) } ?: AccountOutcome.Done
                r is ApiResult.Failed && r.status == 404 -> a?.let { endLocally(it, events::accountGone) } ?: AccountOutcome.Done
                a == null -> AccountOutcome.SessionEnded
                else -> outcome(r)
            }
        }
    }

    /** Single-flight: a caller that waited while another refreshed gets that token instead of refreshing again. */
    private suspend fun refresh(stale: String?): TokenResult = mutex.withLock {
        val a = account ?: return@withLock TokenResult.SignedOut
        access?.takeIf { it.token != stale && fresh(it) }?.let { return@withLock TokenResult.Token(it.token) }
        when (val r = api.refresh(a.refreshToken)) {
            is ApiResult.Ok -> {
                val pair = r.value
                if (pair.userId != null && pair.userId != a.userId) {
                    log("refresh: reply for another user ignored")
                    return@withLock TokenResult.Unavailable(AccountOutcome.Failed(null))
                }
                val next = a.copy(refreshToken = pair.refreshToken)
                // The contract: the new refresh token is durable before the new access token is used. If the save
                // fails, the old token still works (the previous generation, while the new pair is unused).
                if (!save(next)) return@withLock TokenResult.Unavailable(AccountOutcome.Failed(null))
                account = next
                access = Access(pair.accessToken, expiry(pair))
                TokenResult.Token(pair.accessToken)
            }
            is ApiResult.Failed -> if (r.status == 401) {
                endLocally(a, events::signedOut)
                TokenResult.SignedOut
            } else TokenResult.Unavailable(outcome(r))
            else -> TokenResult.Unavailable(outcome(r))
        }
    }

    /** Clears the in-memory and stored session; a file that will not delete is retried at the next start. */
    private suspend fun endLocally(a: StoredAccount, event: (String) -> Unit): AccountOutcome {
        account = null
        access = null
        val cleared = withContext(io) { runCatching { store.clear() }.isSuccess }
        if (!cleared) log("account: could not delete the stored session")
        _state.value = AccountState.SignedOut
        event(a.userId)
        return AccountOutcome.Done
    }

    private suspend fun save(a: StoredAccount): Boolean = withContext(io) {
        try {
            store.save(a)
            true
        } catch (e: IOException) {
            log("account: save failed (${e.javaClass.simpleName})")
            false
        }
    }

    private fun expiry(p: TokenPair) = nowMs() + p.accessTokenExpiresInSeconds.coerceAtMost(MAX_ACCESS_S) * 1000
    private fun fresh(a: Access) = nowMs() < a.expiresAtMs - EARLY_MS

    private fun TokenResult.asApi(): ApiResult<Nothing> = when (this) {
        is TokenResult.SignedOut -> ApiResult.Failed(401, SIGNED_OUT)
        is TokenResult.Unavailable -> when (val o = outcome) {
            is AccountOutcome.RateLimited -> ApiResult.RateLimited(o.retryAfterMs)
            AccountOutcome.Offline -> ApiResult.NoReply("Offline")
            is AccountOutcome.Failed -> ApiResult.Failed(o.status ?: 0, AuthApi.BAD_REPLY)
            else -> ApiResult.Failed(0)
        }
        is TokenResult.Token -> error("not a failure")
    }

    private fun outcome(r: ApiResult<*>): AccountOutcome = when (r) {
        is ApiResult.Ok -> AccountOutcome.Done
        is ApiResult.NoReply -> AccountOutcome.Offline
        is ApiResult.RateLimited -> AccountOutcome.RateLimited(r.retryAfterMs)
        is ApiResult.Failed -> AccountOutcome.Failed(r.status)
    }

    companion object {
        const val SIGNED_OUT = "signed_out"
        /** Refresh this long before the access token expires, so a call never starts with a dying token. */
        const val EARLY_MS = 30_000L
        private const val MAX_ACCESS_S = 3600L
    }
}
