package com.elasticninja.trainer.domain.safety

import android.content.res.AssetManager
import com.elasticninja.trainer.data.PainCopy

/** Loaded copy, or null in [copy] when the generated asset was unusable (then [panel] is the fallback). */
class SafetyCopy(val copy: PainCopy?, val panel: SafetyPanel)

/** [reader] returns the asset text, or null/throws when it is missing. */
class SafetyCopySource(private val reader: () -> String?, private val fallback: SafetyPanel) {
    /** Does IO; call off the main thread. Any reader failure falls back. */
    fun load(): SafetyCopy {
        val text = try { reader() } catch (e: Exception) { null }
        val copy = text?.let { PainCopy.parse(it) } ?: return SafetyCopy(null, fallback)
        return SafetyCopy(copy, SafetyPanel.from(copy))
    }

    companion object {
        const val ASSET_PATH = "copy/pain-copy.json"

        /** Reads at most MAX_BYTES + 1 bytes (so oversize is detectable); null on IOException. */
        fun assetReader(assets: AssetManager): () -> String? = {
            try {
                assets.open(ASSET_PATH).use { String(it.readNBytes(PainCopy.MAX_BYTES + 1), Charsets.UTF_8) }
            } catch (e: java.io.IOException) {
                null
            }
        }
    }
}
