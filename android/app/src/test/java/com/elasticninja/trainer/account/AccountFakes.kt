package com.elasticninja.trainer.account

import java.io.IOException

/** A scripted backend: each route answers from its own queue; every exchange is written to [log]. */
class FakeTransport(private val log: MutableList<String> = mutableListOf()) : HttpTransport {
    val requests = mutableListOf<HttpRequest>()
    private val routes = mutableMapOf<String, ArrayDeque<suspend (HttpRequest) -> HttpResponse>>()

    fun on(method: String, path: String, answer: suspend (HttpRequest) -> HttpResponse) {
        routes.getOrPut("$method $path") { ArrayDeque() }.addLast(answer)
    }
    fun reply(method: String, path: String, code: Int, body: String = "", retryAfter: String? = null) =
        on(method, path) { HttpResponse(code, body, retryAfter) }
    fun lose(method: String, path: String) = on(method, path) { throw IOException("reply lost") }

    fun count(path: String) = requests.count { it.path == path }

    override suspend fun send(request: HttpRequest): HttpResponse {
        requests += request
        log += "send ${request.path} bearer=${request.bearer}"
        val q = routes["${request.method} ${request.path}"] ?: throw AssertionError("unexpected $request")
        val answer = q.removeFirstOrNull() ?: throw AssertionError("no more replies for $request")
        return answer(request)
    }
}

class MemoryStore(private val log: MutableList<String> = mutableListOf(), var saved: StoredAccount? = null) : TokenStore {
    var failSaves = false
    override fun load() = saved
    override fun save(account: StoredAccount) {
        if (failSaves) throw IOException("disk full")
        log += "save ${account.refreshToken}"
        saved = account
    }
    override fun clear() {
        log += "clear"
        saved = null
    }
}

class RecordingEvents : AccountEvents {
    val seen = mutableListOf<String>()
    override fun signedIn(userId: String) { seen += "signedIn $userId" }
    override fun signedOut(userId: String) { seen += "signedOut $userId" }
    override fun accountDeleted(userId: String) { seen += "accountDeleted $userId" }
    override fun accountGone(userId: String) { seen += "accountGone $userId" }
}

/**
 * Not encryption: flips bytes and adds a key-generation marker, so tests can tell sealed from plain, detect
 * tampering, and see that destroying the key makes old files unreadable. [failEncrypt] simulates Keystore errors.
 */
class FakeCipher : TokenCipher {
    var key: Byte = 0x7F
    var failEncrypt: (() -> Exception)? = null
    var destroyed = 0
    override fun encrypt(plain: ByteArray): ByteArray {
        failEncrypt?.let { throw it() }
        return byteArrayOf(key) + plain.map { (it.toInt() xor 0x5A).toByte() }
    }
    override fun decrypt(sealed: ByteArray): ByteArray {
        if (sealed.isEmpty() || sealed[0] != key) throw java.security.GeneralSecurityException("bad")
        return sealed.drop(1).map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
    }
    override fun destroyKey() {
        destroyed++
        key = (key - 1).toByte()
    }
}

fun pairJson(access: String, refresh: String, userId: String? = "u1", expiresIn: Long = 900, extra: String = "") =
    buildString {
        append("{\"accessToken\":\"$access\",\"accessTokenExpiresIn\":$expiresIn,\"refreshToken\":\"$refresh\"")
        if (userId != null) append(",\"userId\":\"$userId\"")
        append(extra)
        append("}")
    }

const val NONCE_JSON = "{\"nonce\":\"n-1\",\"expiresIn\":600}"
