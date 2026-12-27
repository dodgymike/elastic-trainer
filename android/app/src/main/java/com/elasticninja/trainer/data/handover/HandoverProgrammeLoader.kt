package com.elasticninja.trainer.data.handover

import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.ResultTest
import com.elasticninja.trainer.model.v2.Week
import java.io.InputStream

/** The v2 programme plus its parsed pose diagrams (null when absent or invalid), so the UI parses them once. */
data class LoadedProgramme(val programme: Programme, val poses: HandoverPoses?)

/** Supplies the designer programme, or null so the caller falls back to the bundled 5-week v1 plan. */
fun interface ProgrammeSource {
    fun load(): LoadedProgramme?
}

/** Maps the generated handover assets onto the v2 model. Null for a missing, oversize or invalid asset. */
object HandoverProgrammeLoader {
    const val PROGRAMME_ASSET = "programmes/first-chair-28d.json"
    const val POSES_ASSET = "diagrams/first-chair-poses.json"
    const val DEFAULT_TITLE = "28-day programme"
    const val DAYS_PER_WEEK = 7

    /** [posesJson] null or unparsable leaves every diagramKey null; it never rejects the programme. */
    fun fromJson(programmeJson: String?, posesJson: String? = null, title: String = DEFAULT_TITLE): Programme? {
        return load(programmeJson, posesJson, title)?.programme
    }

    /** Like [fromJson], keeping the parsed poses. */
    fun load(programmeJson: String?, posesJson: String? = null, title: String = DEFAULT_TITLE): LoadedProgramme? {
        val raw = programmeJson?.let(::parseHandoverProgramme) ?: return null
        val poses = posesJson?.let(::parseHandoverPoses)
        return map(raw, poses, title)?.let { LoadedProgramme(it, poses) }
    }

    fun map(raw: HandoverProgramme, poses: HandoverPoses?, title: String = DEFAULT_TITLE): Programme? {
        if (raw.id.isBlank() || raw.weeks.isEmpty()) return null
        val weeks = raw.weeks.mapIndexed { wi, w ->
            if (w.days.size != DAYS_PER_WEEK) return null
            Week(w.name, w.sub, w.text, w.days.mapIndexed { di, d ->
                if (d.minutes < 0) return null
                val items = d.items.map { i ->
                    if (i.exercise !in raw.exercises || i.dose.isBlank()) return null
                    Item(i.exercise, i.dose, raw.testFeeds[i.exercise])
                }
                Day(wi * DAYS_PER_WEEK + di, d.title, d.minutes, restDay = d.minutes == 0, items)
            })
        }
        val exercises = raw.exercises.mapValues { (key, e) ->
            Exercise(
                key = key,
                kind = e.kind,
                name = e.homeName,
                howTo = e.homeHow,
                // The extractor resolves gym text to home where the page had none; keep only real gym text.
                gymName = e.gymName.takeIf { it.isNotBlank() && it != e.homeName },
                gymHowTo = e.gymHow.takeIf { it.isNotBlank() && it != e.homeHow },
                cue = raw.cues[key],
                gymCue = raw.gymCues[key],
                easier = e.easier,
                logsWeight = e.logsWeight,
                diagramKey = key.takeIf { poses?.forExercise(it, gym = false) != null },
            )
        }
        val columns = raw.testColumns.mapKeys { (week, _) -> week.toIntOrNull() ?: return null }
        return Programme(
            raw.id, title, weeks, exercises,
            tests = raw.tests.map { ResultTest(it.key, it.name, it.area, it.unit) },
            testFeeds = raw.testFeeds,
            testColumns = columns,
            ownAchievements = raw.ownAchievements,
        )
    }
}

/**
 * Reads the generated assets through [open] (e.g. AssetManager.open, null when absent), at most
 * [MAX_HANDOVER_ASSET_BYTES] each, so an oversize asset is never read whole.
 */
class AssetProgrammeSource(private val open: (String) -> InputStream?) : ProgrammeSource {
    override fun load(): LoadedProgramme? {
        val programme = readCapped(HandoverProgrammeLoader.PROGRAMME_ASSET) ?: return null
        return HandoverProgrammeLoader.load(programme, readCapped(HandoverProgrammeLoader.POSES_ASSET))
    }

    private fun readCapped(path: String): String? = try {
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
    } catch (e: java.io.IOException) {
        null
    }
}
