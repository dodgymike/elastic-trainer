package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.model.v2.Programme

/** The v2 home's four screens, in bar order (D24). [extra] is the debug preview's `--es tab` value. */
enum class HomeTab(val extra: String) {
    PROGRESS("progress"), TODAY("today"), WENT("went"), SETTINGS("settings");

    companion object {
        /** The tab for a preview extra or a saved name; Progress when unknown. */
        fun from(value: String?): HomeTab = entries.firstOrNull { it.extra == value || it.name == value } ?: PROGRESS
    }
}

/** Tab moves, kept free of Compose so they are unit-tested (D24). */
object HomeNav {
    /** Where system back goes from [tab]: Progress from the other three; null from Progress, so back leaves. */
    fun back(tab: HomeTab): HomeTab? = if (tab == HomeTab.PROGRESS) null else HomeTab.PROGRESS

    /** A trail-map day tap selects that day, then shows it on Today. */
    fun trailTap(dayIndex: Int, selectDay: (Int) -> Unit): HomeTab {
        selectDay(dayIndex)
        return HomeTab.TODAY
    }

    /** Settings' Done returns to Progress. */
    val afterSettingsDone: HomeTab = HomeTab.PROGRESS

    /** The day [delta] steps from [dayIndex] in programme order, across weeks; null past either end. */
    fun stepDay(programme: Programme, dayIndex: Int, delta: Int): Int? {
        val days = programme.weeks.flatMap { it.days }
        val at = days.indexOfFirst { it.index == dayIndex }
        if (at < 0) return null
        return days.getOrNull(at + delta)?.index
    }
}

/**
 * Today's list rows in order. Scroll targets ("Show me") are looked up here, never hard-coded, so adding a row
 * cannot send the scroll to the wrong place (D24).
 */
sealed interface TodayRow {
    val key: String

    data object Weeks : TodayRow { override val key = "weeks" }
    data object SheetTop : TodayRow { override val key = "sheet-top" }
    data class Card(val dayIndex: Int, val position: Int) : TodayRow { override val key = "item-$dayIndex-$position" }
    data object SheetBottom : TodayRow { override val key = "sheet-bottom" }
    data object BottomSpace : TodayRow { override val key = "bottom-space" }

    companion object {
        fun list(dayIndex: Int, positions: List<Int>): List<TodayRow> =
            listOf(Weeks, SheetTop) + positions.map { Card(dayIndex, it) } + listOf(SheetBottom, BottomSpace)

        /** The row holding the day's advice banner (the day head's sheet). */
        fun adviceIndex(rows: List<TodayRow>): Int = rows.indexOf(SheetTop)
    }
}
