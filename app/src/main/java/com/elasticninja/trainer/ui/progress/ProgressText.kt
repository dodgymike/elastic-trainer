package com.elasticninja.trainer.ui.progress

import com.elasticninja.trainer.data.ImportResult
import java.io.IOException
import java.io.InputStream
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Pure copy and helpers for the progress screen, kept out of Compose so they are unit-tested. */
object ProgressText {
    const val MAX_IMPORT_BYTES = 1_000_000

    /** Big headline + optional smaller line under it. */
    data class Countdown(val headline: String, val detail: String?)

    fun countdown(daysToEvent: Long): Countdown = when {
        daysToEvent < 0 -> Countdown("Event passed", null)
        daysToEvent == 0L -> Countdown("Event week!", "It starts today")
        daysToEvent < 7 -> Countdown("Event week!", "${days(daysToEvent)} to go")
        else -> Countdown("${days(daysToEvent)} to go", null)
    }

    private fun days(n: Long) = if (n == 1L) "1 day" else "$n days"

    fun eventDate(epochDay: Long, locale: Locale = Locale.getDefault()): String =
        LocalDate.ofEpochDay(epochDay).format(DateTimeFormatter.ofPattern("EEE d MMM yyyy", locale))

    fun startButton(title: String, minutes: Int): String = "Start next session: $title (~$minutes min)"

    fun importMessage(result: ImportResult, maxErrors: Int = 3): String = when (result) {
        is ImportResult.Ok -> "Imported ${plural(result.exercises, "exercise")}, ${plural(result.sessions, "session")}"
        is ImportResult.Invalid -> {
            val shown = result.errors.take(maxErrors)
            val more = result.errors.size - shown.size
            buildString {
                append("Import failed: ")
                append(if (shown.isEmpty()) "the file is not a valid programme" else shown.joinToString("; "))
                if (more > 0) append(" (+$more more)")
            }
        }
    }

    private fun plural(n: Int, word: String) = if (n == 1) "1 $word" else "$n ${word}s"

    /** Reads UTF-8 text, refusing anything over [limit] bytes without reading it all into memory. */
    @Throws(IOException::class)
    fun readCapped(input: InputStream, limit: Int = MAX_IMPORT_BYTES): String {
        val buf = ByteArray(limit + 1)
        var total = 0
        while (total <= limit) {
            val n = input.read(buf, total, buf.size - total)
            if (n < 0) break
            total += n
        }
        if (total > limit) throw TooLargeException(limit)
        return String(buf, 0, total, Charsets.UTF_8).removePrefix("\uFEFF")
    }

    class TooLargeException(limit: Int) : IOException("File is larger than ${limit / 1_000_000} MB")
}
