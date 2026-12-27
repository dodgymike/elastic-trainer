package com.elasticninja.trainer.upload

import com.elasticninja.trainer.account.AccountSession
import com.elasticninja.trainer.account.AccountState
import com.elasticninja.trainer.account.AuthApi
import com.elasticninja.trainer.account.HttpRequest
import com.elasticninja.trainer.account.HttpTransport
import com.elasticninja.trainer.account.TokenResult
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

/** The runner's [OutboxSaver] over the app's one [OutboxStore]: read, change and write under its lock (D31). */
class StoreOutboxSaver(private val store: OutboxStore) : OutboxSaver {
    override suspend fun save(change: (OutboxState) -> OutboxState): OutboxState? = store.apply(change)
}

/**
 * [UploadTokens] from the signed-in [AccountSession] ([session] is asked at each call, null when there is none). A
 * token comes with the account that is signed in before and after it was fetched. Every failure other than signed
 * out or account gone (no network, 503, a bad reply, any exception) is [RefreshOutcome.Unavailable].
 */
class SessionUploadTokens(private val session: () -> AccountSession?) : UploadTokens {
    /** The last token handed out, for a single-flight refresh after a 401; cleared once nobody is signed in. */
    @Volatile internal var lastToken: String? = null
        private set

    override suspend fun accessToken(): AccountToken? {
        val s = session() ?: return null.also { lastToken = null }
        val before = signedIn(s) ?: return null.also { lastToken = null }
        val t = try {
            s.accessToken()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        val token = (t as? TokenResult.Token)?.value ?: return null
        if (signedIn(s) != before) return null.also { lastToken = null }
        lastToken = token
        return AccountToken(before, token)
    }

    override suspend fun refreshAfter401(): RefreshOutcome {
        val s = session() ?: return RefreshOutcome.SignedOut.also { lastToken = null }
        return try {
            when (s.refreshAfter401(lastToken)) {
                is TokenResult.Token -> RefreshOutcome.Refreshed
                TokenResult.SignedOut -> RefreshOutcome.SignedOut.also { lastToken = null }
                TokenResult.AccountGone -> RefreshOutcome.AccountGone.also { lastToken = null }
                is TokenResult.Unavailable -> RefreshOutcome.Unavailable
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RefreshOutcome.Unavailable
        }
    }

    private fun signedIn(s: AccountSession): String? = (s.state.value as? AccountState.SignedIn)?.userId
}

/**
 * `POST /v1/results` over [http] (in the app a transport capped at [ResultsReply.MAX_BODY_CHARS], with the fixed
 * User-Agent). A longer reply throws, which the runner treats as no reply. Retry-After (seconds or an HTTP date) is
 * rounded up to whole seconds. Nothing here logs: not the reply, the body, the token or an exception message.
 */
class HttpUploadSender(private val http: HttpTransport, private val nowMs: () -> Long) : UploadSender {
    override suspend fun send(body: String, accessToken: String): UploadHttpReply {
        val r = http.send(HttpRequest("POST", PATH, body, bearer = accessToken))
        if (r.body.length > ResultsReply.MAX_BODY_CHARS) throw IOException("Reply too large")
        val retryAfter = AuthApi.retryAfterMs(r.retryAfter, nowMs())?.let { (it + 999) / 1000 }
        return UploadHttpReply(r.code, r.body.ifEmpty { null }, retryAfter)
    }

    companion object {
        const val PATH = "/v1/results"
    }
}
