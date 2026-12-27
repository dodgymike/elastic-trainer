package com.elasticninja.trainer.domain.progress

import com.elasticninja.trainer.model.v2.Mode
import java.time.LocalDate
import java.time.format.DateTimeParseException
import kotlinx.serialization.Serializable

/**
 * Progress through one v2 programme (D11: kept per programme). Days are keyed by [com.elasticninja.trainer.model.v2.Day.index],
 * items by their position in the day. Every field has a default so older or newer JSON still decodes.
 */
@Serializable
data class ProgressState(
    val programmeId: String = "",
    /** Day index -> ticked item positions. */
    val ticks: Map<Int, Set<Int>> = emptyMap(),
    /** Day indexes that count as done (set by a full tick sheet or by marking the day). */
    val done: Set<Int> = emptySet(),
    /** ISO yyyy-MM-dd, or blank. Stored as text like the page, so a bad value reads as "no start date". */
    val startDate: String = "",
    /** Day index -> ([weightKey] -> logged weight or reps), for "Last time". */
    val weights: Map<Int, Map<String, String>> = emptyMap(),
    /** Results key -> [start, halfway, finish] as entered text ("" = blank), like the page. See [TestScores]. */
    val tests: Map<String, List<String>> = emptyMap(),
    /** Ticked positions in [com.elasticninja.trainer.model.v2.Programme.ownAchievements]. */
    val own: Set<Int> = emptySet(),
    /** User-added achievements, in the order added. See [Achievements.addCustom]. */
    val custom: List<CustomAchievement> = emptyList(),
    /** Day index -> pain log. On-device only: never part of the upload (ResultExport). See [PainLog]. */
    val pain: Map<Int, PainEntry> = emptyMap(),
) {
    /**
     * The parsed start date; a getter, so it is never serialized. An impossible date (month 13, Feb 30) reads as
     * no start date, a deliberate departure from the page's JS Date rollover (DECISIONS.md D11).
     */
    val start: LocalDate? get() = parseStart(startDate)

    fun withStart(date: LocalDate?): ProgressState = copy(startDate = date?.toString() ?: "")

    companion object {
        private val ISO_DATE = Regex("""^\d{4}-\d\d-\d\d$""")

        /** The page keys weights by place and move ("home:squat"), so home and gym keep separate histories. */
        fun weightKey(mode: Mode, exerciseKey: String): String = "${mode.name.lowercase()}:$exerciseKey"

        private fun parseStart(s: String): LocalDate? =
            if (!ISO_DATE.matches(s)) null else try { LocalDate.parse(s) } catch (e: DateTimeParseException) { null }
    }
}

/** One user-added achievement: its text and whether it is ticked. */
@Serializable
data class CustomAchievement(val text: String = "", val on: Boolean = false)

/** One day's pain log: each area 0-10, or null when not logged, plus a free-text note. */
@Serializable
data class PainEntry(val area1: Int? = null, val area2: Int? = null, val note: String = "")
