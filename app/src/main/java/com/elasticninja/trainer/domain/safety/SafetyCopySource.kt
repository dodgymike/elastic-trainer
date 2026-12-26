package com.elasticninja.trainer.domain.safety

import com.elasticninja.trainer.data.PainCopy

/** Loaded copy, or null in [copy] when the generated asset was unusable (then [panel] is the fallback). */
class SafetyCopy(val copy: PainCopy?, val panel: SafetyPanel)

/** [reader] returns the asset text, or null/throws when it is missing. */
class SafetyCopySource(private val reader: () -> String?, private val fallback: SafetyPanel) {
    fun load(): SafetyCopy {
        val text = try { reader() } catch (e: java.io.IOException) { null }
        val copy = text?.let { PainCopy.parse(it) } ?: return SafetyCopy(null, fallback)
        return SafetyCopy(copy, SafetyPanel.from(copy))
    }

    companion object {
        const val ASSET_PATH = "copy/pain-copy.json"
    }
}
