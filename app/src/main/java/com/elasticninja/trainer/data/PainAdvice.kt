package com.elasticninja.trainer.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/**
 * Pain-log copy extracted from the designer page by scripts/extract-pain-copy.mjs into
 * assets/copy/pain-copy.json. The wording stays out of git (D9), so nothing here names it.
 */
@Serializable
data class PainCopy(
    val areas: List<Area>,
    val stop: String,
    val headingTemplate: String,
    val panelTitle: String,
    val notLogged: String,
    val rules: List<Rule>,
    val urgent: Rule,
    val notTreatment: String,
) {
    @Serializable
    data class Area(val id: String, val label: String, val logLabel: String, val ease: String)

    @Serializable
    data class Rule(val heading: String, val text: String)

    /** Fills both tokens in one pass, so a label holding "{score}" stays literal. */
    fun heading(area: Area, score: Int): String =
        TOKEN.replace(headingTemplate) { if (it.groupValues[1] == "label") area.label else score.toString() }

    companion object {
        private val TOKEN = Regex("\\{(label|score)\\}")
        const val MAX_BYTES = 64 * 1024
        const val MAX_DEPTH = 8  // the schema itself nests 3 deep

        /** Null when the copy is too big, too deeply nested, malformed or not two areas; callers then show no advice copy. */
        fun parse(json: String): PainCopy? {
            if (json.length > MAX_BYTES || json.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return null
            if (BundleValidator.nestingDepth(json) > MAX_DEPTH) return null
            val copy = try {
                AppJson.decodeFromString(serializer(), json)
            } catch (e: SerializationException) {
                return null
            } catch (e: IllegalArgumentException) {
                return null
            } catch (e: StackOverflowError) {
                return null
            }
            return copy.takeIf { it.areas.size == 2 }
        }
    }
}

/** One line of advice: [heading] is the page's bold part, [text] the rest. */
data class PainAdviceLine(val areaId: String, val score: Int, val stop: Boolean, val heading: String, val text: String)

/** Port of the designer page's painNote(): the higher of today's and the previous day's score decides. */
object PainAdvice {
    /**
     * Scores are 0–10, or null when not logged. Above 5 says stop; above 3 says ease off.
     * "Previous day" means the previous programme day, not the previous calendar day.
     */
    fun advise(copy: PainCopy, area1Today: Int?, area1Prev: Int?, area2Today: Int?, area2Prev: Int?): List<PainAdviceLine> {
        require(copy.areas.size == 2) { "pain copy needs exactly two areas" }
        return listOfNotNull(
            line(copy, copy.areas[0], worst(area1Today, area1Prev)),
            line(copy, copy.areas[1], worst(area2Today, area2Prev)),
        )
    }

    private fun worst(today: Int?, prev: Int?) = maxOf(today ?: 0, prev ?: 0)

    private fun line(copy: PainCopy, area: PainCopy.Area, score: Int): PainAdviceLine? = when {
        score > 5 -> PainAdviceLine(area.id, score, true, copy.heading(area, score), copy.stop)
        score > 3 -> PainAdviceLine(area.id, score, false, copy.heading(area, score), area.ease)
        else -> null
    }
}
