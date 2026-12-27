package com.elasticninja.trainer.account

import com.elasticninja.trainer.data.AtomicFiles
import com.elasticninja.trainer.data.FileOps
import com.elasticninja.trainer.data.RealFileOps
import java.io.File
import java.security.GeneralSecurityException
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/** The only account data kept on the phone: the backend's user id and the current refresh token. */
@Serializable
data class StoredAccount(val userId: String, val refreshToken: String) {
    override fun toString() = "StoredAccount(userId=$userId)"
}

interface TokenStore {
    /**
     * The saved account, or null when signed out or unreadable. A file that definitely cannot be decrypted or parsed
     * is deleted; a transient read error leaves it for the next start.
     */
    fun load(): StoredAccount?
    /** Durable when it returns (fsync + rename); throws otherwise. */
    fun save(account: StoredAccount)
    /** Deletes the session. If the file stays behind, the key is destroyed so it can never be read; then throws. */
    fun clear()
}

/** Seals bytes with a key that never leaves the device (Android Keystore AES-GCM in the app). */
interface TokenCipher {
    fun encrypt(plain: ByteArray): ByteArray
    /** Throws GeneralSecurityException on a wrong or missing key, or tampered data. */
    fun decrypt(sealed: ByteArray): ByteArray
    /** Deletes the key, so everything sealed with it is unreadable; a new one is made at the next encrypt. */
    fun destroyKey()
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
        val text = try {
            files.readText(f)
        } catch (e: java.io.IOException) {
            return null // transient: keep the file for the next start
        }
        val account = try {
            val plain = cipher.decrypt(Base64.getDecoder().decode(text.trim()))
            AuthApi.json.decodeFromString(StoredAccount.serializer(), plain.toString(Charsets.UTF_8))
                .takeIf { AuthApi.validUserId(it.userId) && AuthApi.validToken(it.refreshToken) }
        } catch (e: GeneralSecurityException) {
            null
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null // not base64, or decoded text that is not a valid account
        } catch (e: Exception) {
            return null // anything else (a Keystore hiccup) is treated as transient
        }
        if (account == null) runCatching { files.delete(f) }
        return account
    }

    override fun save(account: StoredAccount) {
        dir.mkdirs()
        val plain = AuthApi.json.encodeToString(StoredAccount.serializer(), account).toByteArray(Charsets.UTF_8)
        files.write(file, Base64.getEncoder().encodeToString(cipher.encrypt(plain)))
    }

    override fun clear() {
        try {
            files.deleteOrThrow(file)
        } catch (e: Exception) {
            runCatching { cipher.destroyKey() } // the leftover file then fails to decrypt and load() removes it
            throw e
        }
    }

    companion object {
        const val FILE = "account.v1"
    }
}
