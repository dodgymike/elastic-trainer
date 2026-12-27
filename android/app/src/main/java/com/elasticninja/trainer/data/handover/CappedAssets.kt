package com.elasticninja.trainer.data.handover

import java.io.IOException
import java.io.InputStream
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Bundled-asset limits shared by the handover programme and the post-run routine loaders. */
internal object CappedAssets {
    val json = Json { ignoreUnknownKeys = true }

    /** [path] through [open] (null when absent), or null when it is over [MAX_HANDOVER_ASSET_BYTES] or unreadable. */
    fun read(open: (String) -> InputStream?, path: String): String? = try {
        open(path)?.use { s ->
            // InputStream.readNBytes needs API 33; minSdk is 26.
            val buf = ByteArray(MAX_HANDOVER_ASSET_BYTES + 1)
            var n = 0
            while (n < buf.size) {
                val r = s.read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
            }
            if (n > MAX_HANDOVER_ASSET_BYTES) null else buf.decodeToString(0, n)
        }
    } catch (e: IOException) {
        null
    }

    /** Null when [text] is over the cap or does not decode as [T]. */
    inline fun <reified T> decode(text: String): T? {
        // UTF-8 is at most 3 bytes per UTF-16 unit, so skip the encode when it cannot exceed the cap.
        if (text.length * 3 > MAX_HANDOVER_ASSET_BYTES && text.encodeToByteArray().size > MAX_HANDOVER_ASSET_BYTES) return null
        return try {
            json.decodeFromString<T>(text)
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }
}
