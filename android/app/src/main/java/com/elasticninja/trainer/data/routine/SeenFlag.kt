package com.elasticninja.trainer.data.routine

import java.io.File
import java.io.IOException

/**
 * A one-way local flag kept as an empty marker [file], e.g. "the post-run safety text has been shown" (D40). Never
 * uploaded and not in the backup rules; a failed write only means the text opens again next time.
 */
class SeenFlag(private val file: File) {
    @Volatile private var cached: Boolean? = null

    /** True once [markSeen] has written the marker. A tiny file check; safe to call from the main thread. */
    fun seen(): Boolean = cached ?: file.exists().also { cached = it }

    /** Writes the marker; true once it exists. */
    fun markSeen(): Boolean {
        if (seen()) return true
        val ok = try {
            file.parentFile?.mkdirs()
            file.createNewFile() || file.exists()
        } catch (e: IOException) {
            false
        } catch (e: SecurityException) {
            false
        }
        if (ok) cached = true
        return ok
    }

    companion object {
        const val POST_RUN_SAFETY_FILE = "post-run-safety-seen"
    }
}
