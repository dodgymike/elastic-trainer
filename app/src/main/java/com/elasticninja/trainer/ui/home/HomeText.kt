package com.elasticninja.trainer.ui.home

/** Home screen copy, kept pure so it is unit-tested. Dates arrive already formatted for the locale. */
object HomeText {
    fun countLine(completed: Int, total: Int, readyFrom: String?): String =
        if (total > 0 && completed == total) "All $total days done. Go ride."
        else "$completed of $total days done" + (readyFrom?.let { ". Ready to ride from $it" } ?: "")

    fun dayLine(week: Int, day: Int, date: String?, minutes: Int): String =
        "Week $week, day $day" + (date?.let { ", $it" } ?: "") + (if (minutes > 0) ". About $minutes minutes" else "")

    fun dayTabLabel(number: Int, title: String, done: Boolean): String =
        "Day $number: $title" + if (done) ", done" else ""

    fun doneButton(done: Boolean): String = if (done) "Mark as not done" else "Mark day as done"

    const val DONE_NOTE = "Done. Nice work."
}
