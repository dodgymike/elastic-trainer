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
    const val MAX_DEPTH = 32
    private val ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")

    private const val NOT_VALID = "this isn't a valid plan file."

    /** Plain wording only; the parser text is used just to find a line number and is never echoed. */
    private fun plainParseError(e: Exception, json: String): String {
        val offset = Regex("offset (\\d+)").find(e.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
        if (offset == null || offset > json.length) return NOT_VALID
        val line = 1 + json.take(offset).count { it == '\n' }
        return "this isn't a valid plan file (problem near line $line)."
    }

    /** Returns the bundle and no errors, or null and up to [MAX_ERRORS] readable errors. */
    fun validate(json: String): Pair<ProgrammeBundle?, List<String>> {
        if (json.length > MAX_CHARS) return null to listOf("File is too large (limit $MAX_CHARS characters)")
        if (nestingDepth(json) > MAX_DEPTH) return null to listOf(NOT_VALID)
        val bundle = try {
            AppJson.decodeFromString<ProgrammeBundle>(json)
        } catch (e: StackOverflowError) {
            return null to listOf(NOT_VALID)
        } catch (e: Exception) {
            return null to listOf(plainParseError(e, json))
        }
        if (bundle.schemaVersion != 1) {
            return null to listOf("Unsupported schemaVersion ${bundle.schemaVersion} (expected 1)")
        }
        val errors = collectErrors(bundle)
        return if (errors.isEmpty()) bundle to emptyList() else null to errors.take(MAX_ERRORS)
    }

    /** Max [ / { nesting depth, ignoring string contents; stops early once past the limit. */
    internal fun nestingDepth(json: String): Int {
        var depth = 0
        var max = 0
        var inString = false
        var escaped = false
        for (c in json) {
            if (inString) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') inString = false
            } else when (c) {
                '"' -> inString = true
                '[', '{' -> { depth++; if (depth > max) max = depth; if (max > MAX_DEPTH) return max }
                ']', '}' -> depth = maxOf(0, depth - 1)  // stray closers can't buy extra nesting
            }
        }
        return max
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
        if (!ID_PATTERN.matches(p.id)) err("Plan id must be 1-64 letters, digits, '-' or '_'")
        str("Plan id", p.id); str("Plan name", p.name)
        str("Plan event", p.event); str("Plan description", p.description)
        range("Plan weeks", p.weeks, 1, MAX_WEEKS)

        val seen = HashSet<String>()
        for ((i, e) in b.exercises.withIndex()) {
            val label = if (e.id.isBlank()) "Exercise #${i + 1}" else "Exercise '${e.id.take(60)}'"
            if (!ID_PATTERN.matches(e.id)) err("$label id must be 1-64 letters, digits, '-' or '_'")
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
            if (!ID_PATTERN.matches(s.id)) err("$label id must be 1-64 letters, digits, '-' or '_'")
            else if (!sessionIds.add(s.id)) err("Duplicate session id '${s.id.take(60)}'")
            str("$label id", s.id); str("$label title", s.title); str("$label focus", s.focus)
            if (s.week !in 1..p.weeks.coerceAtLeast(1)) err("$label has week ${s.week} outside 1..${p.weeks}")
            if (s.day !in 1..7) err("$label has day ${s.day} outside 1..7")
            if (s.items.isEmpty()) err("$label has no items")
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
