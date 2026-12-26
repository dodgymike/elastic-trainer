package com.elasticninja.trainer.domain.safety

import android.content.res.Resources
import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.PainCopy

data class SafetyRule(val heading: String, val body: String)

/** What the safety panel shows; [notLogged] is the line for a day with no pain scores. */
data class SafetyPanel(
    val title: String,
    val rules: List<SafetyRule>,
    val urgent: SafetyRule,
    val notTreatment: String,
    val notLogged: String,
    val isFallback: Boolean = false,
) {
    companion object {
        fun from(copy: PainCopy) = SafetyPanel(
            title = copy.panelTitle,
            rules = copy.rules.map { SafetyRule(it.heading, it.text) },
            urgent = SafetyRule(copy.urgent.heading, copy.urgent.text),
            notTreatment = copy.notTreatment,
            notLogged = copy.notLogged,
        )

        /** Generic wording from string resources; never the generated copy. */
        fun fallback(res: Resources) = SafetyPanel(
            title = res.getString(R.string.safety_fallback_title),
            rules = listOf(SafetyRule(res.getString(R.string.safety_fallback_rule_heading), res.getString(R.string.safety_fallback_rule_text))),
            urgent = SafetyRule(res.getString(R.string.safety_fallback_urgent_heading), res.getString(R.string.safety_fallback_urgent_text)),
            notTreatment = res.getString(R.string.safety_fallback_not_treatment),
            notLogged = res.getString(R.string.safety_fallback_not_logged),
            isFallback = true,
        )
    }
}
