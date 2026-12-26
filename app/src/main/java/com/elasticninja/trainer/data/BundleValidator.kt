package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.ProgrammeBundle

/** Validates untrusted import JSON before it can replace the stored programme. */
object BundleValidator {
    const val MAX_CHARS = 1_000_000
    const val MAX_EXERCISES = 500
    const val MAX_SESSIONS = 1000
    const val MAX_ITEMS_PER_SESSION = 50
    const val MAX_STRING = 2000
    const val MAX_WEEKS = 52
    const val MAX_ERRORS = 20

    /** Returns the bundle and no errors, or null and up to [MAX_ERRORS] readable errors. */
    fun validate(json: String): Pair<ProgrammeBundle?, List<String>> {
        if (json.length > MAX_CHARS) return null to listOf("File is too large (limit $MAX_CHARS characters)")
        val bundle = try {
            AppJson.decodeFromString<ProgrammeBundle>(json)
        } catch (e: Exception) {
            return null to listOf("Not a valid programme file: ${e.message?.lineSequence()?.first()?.take(200) ?: "malformed JSON"}")
        }
        if (bundle.schemaVersion != 1) {
            return null to listOf("Unsupported schemaVersion ${bundle.schemaVersion} (expected 1)")
        }
        val errors = collectErrors(bundle)
        return if (errors.isEmpty()) bundle to emptyList() else null to errors.take(MAX_ERRORS)
    }

    private fun collectErrors(b: ProgrammeBundle): List<String> {
        val errors = ArrayList<String>()
        fun err(msg: String) { if (errors.size <= MAX_ERRORS) errors.add(msg) }
        fun str(where: String, s: String) { if (s.length > MAX_STRING) err("$where is longer than $MAX_STRING characters") }
        fun range(where: String, v: Int?, lo: Int, hi: Int) {
            if (v != null && v !in lo..hi) err("$where must be between $lo and $hi (got $v)")
        }
        fun range(where: String, v: Double?, lo: Double, hi: Double) {
            if (v != null && !(v >= lo && v <= hi)) err("$where must be between $lo and $hi (got $v)")
        }

        val p = b.programme
        if (b.exercises.size > MAX_EXERCISES) err("Too many exercises (${b.exercises.size}, limit $MAX_EXERCISES)")
        if (p.sessions.size > MAX_SESSIONS) err("Too many sessions (${p.sessions.size}, limit $MAX_SESSIONS)")
        if (p.id.isBlank()) err("Programme id is blank")
        str("Programme id", p.id); str("Programme name", p.name)
        str("Programme event", p.event); str("Programme description", p.description)
        range("Programme weeks", p.weeks, 1, MAX_WEEKS)

        val seen = HashSet<String>()
        for ((i, e) in b.exercises.withIndex()) {
            val label = if (e.id.isBlank()) "Exercise #${i + 1}" else "Exercise '${e.id.take(60)}'"
            if (e.id.isBlank()) err("$label has a blank id")
            else if (!seen.add(e.id)) err("Duplicate exercise id '${e.id.take(60)}'")
            str("$label id", e.id); str("$label name", e.name); str("$label howTo", e.howTo)
            str("$label muscleGroup", e.muscleGroup)
            e.cues.forEach { str("$label cue", it) }
            range("$label defaultSets", e.defaultSets, 1, 20)
            range("$label defaultReps", e.defaultReps, 1, 200)
            range("$label defaultHoldSeconds", e.defaultHoldSeconds, 1, 600)
            range("$label defaultRepSeconds", e.defaultRepSeconds, 0.5, 30.0)
            range("$label defaultRestSeconds", e.defaultRestSeconds, 0, 600)
        }

        val sessionIds = HashSet<String>()
        for (s in p.sessions) {
            val label = "Session ${s.id.take(60)}"
            if (s.id.isBlank()) err("A session has a blank id")
            else if (!sessionIds.add(s.id)) err("Duplicate session id '${s.id.take(60)}'")
            str("$label id", s.id); str("$label title", s.title); str("$label focus", s.focus)
            if (s.week !in 1..p.weeks.coerceAtLeast(1)) err("$label has week ${s.week} outside 1..${p.weeks}")
            if (s.day !in 1..7) err("$label has day ${s.day} outside 1..7")
            if (s.items.size > MAX_ITEMS_PER_SESSION) err("$label has too many items (${s.items.size}, limit $MAX_ITEMS_PER_SESSION)")
            for (item in s.items) {
                if (item.exerciseId !in seen) err("$label uses unknown exercise '${item.exerciseId.take(60)}'")
                val w = "$label item '${item.exerciseId.take(60)}'"
                range("$w sets", item.sets, 1, 20)
                range("$w reps", item.reps, 1, 200)
                range("$w holdSeconds", item.holdSeconds, 1, 600)
                range("$w restSeconds", item.restSeconds, 0, 600)
            }
        }
        return errors
    }
}
