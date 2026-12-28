package com.elasticninja.trainer.account

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
    /** No Google account on the phone. */
    data object NoGoogleAccount : AccountOutcome
    /** Credential Manager could not run (setup problem). */
    data object GoogleUnavailable : AccountOutcome
    data object Offline : AccountOutcome
    data class RateLimited(val retryAfterMs: Long?) : AccountOutcome
    /** 503: the backend is waking up (section 6); try again shortly. Never signs anyone out. */
    data class ServerWaking(val retryAfterMs: Long?) : AccountOutcome
    /** The backend refused the session, so the phone is signed out now. */
    data object SessionEnded : AccountOutcome
    data class Failed(val status: Int?) : AccountOutcome
    /** Sign-in only: the CDN's per-address limit (a 403 that is not the backend's JSON error). Nothing was saved. */
    data object SignInLimited : AccountOutcome
}

/** Thrown by the ID-token source. */
class IdTokenException(val kind: Kind) : Exception() {
    enum class Kind { CANCELLED, NO_ACCOUNT, UNAVAILABLE }
}

/** An access token for one call, or why there is none. */
sealed interface TokenResult {
    data class Token(val value: String) : TokenResult
    data object SignedOut : TokenResult
    /** The backend said `account_gone`; the phone is signed out and the account's queue purged. */
    data object AccountGone : TokenResult
    data class Unavailable(val outcome: AccountOutcome) : TokenResult
}

/**
 * The signed-in session (docs/backend-api.md sections 2 and 6). The access token lives in memory only; the refresh
 * token and user id go through [store]. One refresh at a time ([mutex]); a rotated refresh token is saved
 * durably before its access token is used. Once the server has replied, the local commit runs NonCancellable so a
 * cancelled caller cannot leave the phone and the server disagreeing. Time is injected; no Android imports.
 * A logout the server could not confirm goes to [pendingLogouts] to retry in the background (kept through a new
 * sign-in: each logout revokes only its own token family).
 */
class AccountSession(
    private val api: AuthApi,
    private val store: TokenStore,
    private val events: AccountEvents,
    private val nowMs: () -> Long,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val log: (String) -> Unit = {},
    private val pendingLogouts: PendingLogouts = NoPendingLogouts,
) {
    private val _state = MutableStateFlow<AccountState>(AccountState.Loading)
    val state: StateFlow<AccountState> = _state

    private val mutex = Mutex()
    @Volatile private var account: StoredAccount? = null
    @Volatile private var access: Access? = null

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
            else -> return signInOutcome(n)
        }
        val idToken = try {
            idTokens(nonce)
        } catch (e: IdTokenException) {
            return when (e.kind) {
                IdTokenException.Kind.CANCELLED -> AccountOutcome.Cancelled
                IdTokenException.Kind.NO_ACCOUNT -> AccountOutcome.NoGoogleAccount
                IdTokenException.Kind.UNAVAILABLE -> AccountOutcome.GoogleUnavailable
            }
        }
        return mutex.withLock {
            if (_state.value is AccountState.SignedIn) return@withLock AccountOutcome.Done
            val pair = when (val r = api.google(idToken)) {
                is ApiResult.Ok -> r.value
                else -> return@withLock signInOutcome(r)
            }
            withContext(NonCancellable) {
                val saved = StoredAccount(pair.userId!!, pair.refreshToken)
                if (!save(saved)) {
                    api.logout(pair.refreshToken) // best effort: a session the phone could not keep should not linger
                    return@withContext AccountOutcome.Failed(null)
                }
                account = saved
                access = Access(pair.accessToken, expiry(pair))
                _state.value = AccountState.SignedIn(saved.userId)
                events.signedIn(saved.userId)
                AccountOutcome.Done
            }
        }
    }

    /** A usable access token, refreshing first if it is missing or about to expire. */
    suspend fun accessToken(): TokenResult {
        load()
        access?.takeIf { fresh(it) }?.let { return TokenResult.Token(it.token) }
        return refresh(stale = access?.token, deleting = false)
    }

    /**
     * The upload job got a 401 with [rejected]: refreshes once, unless another caller already replaced that token
     * (single-flight). `account_gone` and a refused refresh end the session as in [accessToken].
     */
    suspend fun refreshAfter401(rejected: String?): TokenResult {
        load()
        return refresh(stale = rejected ?: access?.token, deleting = false)
    }

    /**
     * Calls [block] with an access token; on a bare 401 refreshes once and retries (section 2). `401 account_gone`
     * signs the phone out and fires [AccountEvents.accountGone]; a refresh the backend refuses signs out.
     */
    suspend fun <T> authorized(block: suspend (accessToken: String) -> ApiResult<T>): ApiResult<T> = authorized(false, block)

    private suspend fun <T> authorized(deleting: Boolean, block: suspend (accessToken: String) -> ApiResult<T>): ApiResult<T> {
        load()
        val first = access?.takeIf { fresh(it) }?.token ?: when (val t = refresh(stale = access?.token, deleting)) {
            is TokenResult.Token -> t.value
            else -> return t.asApi()
        }
        val r = block(first)
        if (r !is ApiResult.Failed || r.status != 401) return r
        if (r.accountGone) {
            gone(deleting)
            return r
        }
        val retry = when (val t = refresh(stale = first, deleting)) {
            is TokenResult.Token -> block(t.value)
            else -> return t.asApi()
        }
        if (retry is ApiResult.Failed && retry.accountGone) gone(deleting)
        return retry
    }

    /**
     * Ends the session here at once and on the backend. A 503, 429, other 5xx or no reply leaves the old refresh token
     * with [pendingLogouts] to retry; any other answer needs nothing more.
     */
    suspend fun signOut(): AccountOutcome {
        var unconfirmed: Pair<String, Long?>? = null
        val done = mutex.withLock {
            val a = account ?: return@withLock AccountOutcome.Done
            val r = api.logout(a.refreshToken)
            withContext(NonCancellable) {
                unconfirmed = when {
                    r is ApiResult.NoReply -> a.refreshToken to null
                    r is ApiResult.RateLimited -> a.refreshToken to r.retryAfterMs
                    r is ApiResult.Failed && r.status in 500..599 -> a.refreshToken to r.retryAfterMs
                    else -> null
                }
                endLocally(a, events::signedOut)
            }
        }
        // After the session lock is released, so a sign-out never holds it while waiting on the retry lock.
        unconfirmed?.let { (token, retryAfter) -> withContext(NonCancellable) { guarded { pendingLogouts.pend(token, retryAfter) } } }
        return done
    }

    private suspend fun guarded(block: suspend () -> Unit) = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("account: logout retry failed (${e.javaClass.simpleName})")
    }

    /**
     * DELETE /v1/me. 204, or `401 account_gone` (an earlier delete got through), signs out and fires
     * [AccountEvents.accountDeleted]. A 404 is never "gone" (API Gateway sends its own); it is a failure.
     */
    suspend fun deleteAccount(): AccountOutcome {
        val userId = (account ?: return AccountOutcome.SessionEnded).userId
        val r = authorized(deleting = true) { api.deleteMe(it) }
        return withContext(NonCancellable) {
            mutex.withLock {
                val a = account?.takeIf { it.userId == userId }
                when {
                    r is ApiResult.Ok -> a?.let { endLocally(it, events::accountDeleted) } ?: AccountOutcome.Done
                    r is ApiResult.Failed && r.accountGone -> AccountOutcome.Done // already ended in authorized()
                    a == null -> AccountOutcome.SessionEnded
                    else -> outcome(r)
                }
            }
        }
    }

    /**
     * The upload job got `401 account_gone` for [userId] from a call made outside this session: end the session as
     * [authorized] would (tokens and file cleared, signed out, [AccountEvents.accountGone] fired once). Nothing
     * happens if [userId] is no longer the signed-in account.
     */
    suspend fun accountGone(userId: String) = withContext(NonCancellable) {
        mutex.withLock { account?.takeIf { it.userId == userId }?.let { endLocally(it, events::accountGone) } }
        Unit
    }

    /** Single-flight: a caller that waited while another refreshed gets that token instead of refreshing again. */
    private suspend fun refresh(stale: String?, deleting: Boolean): TokenResult = mutex.withLock {
        val a = account ?: return@withLock TokenResult.SignedOut
        access?.takeIf { it.token != stale && fresh(it) }?.let { return@withLock TokenResult.Token(it.token) }
        val r = api.refresh(a.refreshToken)
        withContext(NonCancellable) {
            when {
                r is ApiResult.Ok -> {
                    val pair = r.value
                    if (pair.userId != null && pair.userId != a.userId) {
                        log("refresh: reply for another user ignored")
                        return@withContext TokenResult.Unavailable(AccountOutcome.Failed(null))
                    }
                    val next = a.copy(refreshToken = pair.refreshToken)
                    // The contract: the new refresh token is durable before the new access token is used. If the
                    // save fails, the old token still works (the previous generation, while the new pair is unused).
                    if (!save(next)) return@withContext TokenResult.Unavailable(AccountOutcome.Failed(null))
                    account = next
                    access = Access(pair.accessToken, expiry(pair))
                    TokenResult.Token(pair.accessToken)
                }
                r is ApiResult.Failed && r.accountGone -> {
                    endLocally(a, if (deleting) events::accountDeleted else events::accountGone)
                    TokenResult.AccountGone
                }
                r is ApiResult.Failed && r.status == 401 -> {
                    endLocally(a, events::signedOut)
                    TokenResult.SignedOut
                }
                else -> TokenResult.Unavailable(outcome(r))
            }
        }
    }

    private suspend fun gone(deleting: Boolean) = withContext(NonCancellable) {
        mutex.withLock { account?.let { endLocally(it, if (deleting) events::accountDeleted else events::accountGone) } }
    }

    /** Clears the in-memory and stored session. A file that will not delete is made unreadable by [TokenStore.clear]. */
    private suspend fun endLocally(a: StoredAccount, event: (String) -> Unit): AccountOutcome {
        account = null
        access = null
        val cleared = withContext(io) { runCatching { store.clear() }.isSuccess }
        if (!cleared) log("account: could not delete the stored session; its key was destroyed")
        _state.value = AccountState.SignedOut
        event(a.userId)
        return AccountOutcome.Done
    }

    /** Any failure (IO, Keystore, provider) counts as "not saved"; only cancellation propagates. */
    private suspend fun save(a: StoredAccount): Boolean = withContext(io) {
        try {
            store.save(a)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("account: save failed (${e.javaClass.simpleName})")
            false
        }
    }

    private fun expiry(p: TokenPair) = nowMs() + p.accessTokenExpiresInSeconds.coerceAtMost(MAX_ACCESS_S) * 1000
    private fun fresh(a: Access) = nowMs() < a.expiresAtMs - EARLY_MS

    private fun TokenResult.asApi(): ApiResult<Nothing> = when (this) {
        is TokenResult.SignedOut -> ApiResult.Failed(401, SIGNED_OUT)
        is TokenResult.AccountGone -> ApiResult.Failed(401, AuthApi.ACCOUNT_GONE)
        is TokenResult.Unavailable -> when (val o = outcome) {
            is AccountOutcome.RateLimited -> ApiResult.RateLimited(o.retryAfterMs)
            is AccountOutcome.ServerWaking -> ApiResult.Failed(503, retryAfterMs = o.retryAfterMs)
            AccountOutcome.Offline -> ApiResult.NoReply("Offline")
            is AccountOutcome.Failed -> ApiResult.Failed(o.status ?: 0, AuthApi.BAD_REPLY)
            else -> ApiResult.Failed(0)
        }
        is TokenResult.Token -> error("not a failure")
    }

    /** A 403 without the contract's `error` field is the CDN's plain block, not the backend. */
    private fun signInOutcome(r: ApiResult<*>): AccountOutcome =
        if (r is ApiResult.Failed && r.status == 403 && r.error == null) AccountOutcome.SignInLimited else outcome(r)

    private fun outcome(r: ApiResult<*>): AccountOutcome = when (r) {
        is ApiResult.Ok -> AccountOutcome.Done
        is ApiResult.NoReply -> AccountOutcome.Offline
        is ApiResult.RateLimited -> AccountOutcome.RateLimited(r.retryAfterMs)
        is ApiResult.Failed -> if (r.status == 503) AccountOutcome.ServerWaking(r.retryAfterMs) else AccountOutcome.Failed(r.status)
    }

    companion object {
        const val SIGNED_OUT = "signed_out"
        /** Refresh this long before the access token expires, so a call never starts with a dying token. */
        const val EARLY_MS = 30_000L
        private const val MAX_ACCESS_S = 3600L
    }
}
