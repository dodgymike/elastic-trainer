package com.elasticninja.trainer.account

import com.elasticninja.trainer.data.AtomicFiles
import com.elasticninja.trainer.data.FileOps
import com.elasticninja.trainer.data.RealFileOps
import java.io.File
import java.util.Base64
import kotlinx.serialization.Serializable

/** The only account data kept on the phone: the backend's user id and the current refresh token. */
@Serializable
data class StoredAccount(val userId: String, val refreshToken: String) {
    override fun toString() = "StoredAccount(userId=$userId)"
}

interface TokenStore {
    /** The saved account, or null when signed out or when the file cannot be read back (it is then deleted). */
    fun load(): StoredAccount?
    /** Durable when it returns (fsync + rename); throws IOException otherwise. */
    fun save(account: StoredAccount)
    /** Throws IOException if the file stays behind. */
    fun clear()
}

/** Seals bytes with a key that never leaves the device (Android Keystore AES-GCM in the app). */
interface TokenCipher {
    fun encrypt(plain: ByteArray): ByteArray
    /** Throws on a wrong key or tampered data. */
    fun decrypt(sealed: ByteArray): ByteArray
}

/**
 * One encrypted file, [FILE] in [dir] (the app passes noBackupFilesDir, which backup never includes; D30).
 * Written atomically; an unreadable file (key gone after a restore, tampering) counts as signed out.
 */
class FileTokenStore(private val dir: File, private val cipher: TokenCipher, ops: FileOps = RealFileOps) : TokenStore {
    private val files = AtomicFiles(ops)
    private val file get() = File(dir, FILE)

    override fun load(): StoredAccount? {
        val f = file
        if (!f.isFile) return null
        val account = runCatching {
            val plain = cipher.decrypt(Base64.getDecoder().decode(files.readText(f).trim()))
            AuthApi.json.decodeFromString(StoredAccount.serializer(), plain.toString(Charsets.UTF_8))
        }.getOrNull()?.takeIf { AuthApi.validUserId(it.userId) && AuthApi.validToken(it.refreshToken) }
        if (account == null) runCatching { files.delete(f) }
        return account
    }

    override fun save(account: StoredAccount) {
        dir.mkdirs()
        val plain = AuthApi.json.encodeToString(StoredAccount.serializer(), account).toByteArray(Charsets.UTF_8)
        files.write(file, Base64.getEncoder().encodeToString(cipher.encrypt(plain)))
    }

    override fun clear() = files.deleteOrThrow(file)

    companion object {
        const val FILE = "account.v1"
    }
}
