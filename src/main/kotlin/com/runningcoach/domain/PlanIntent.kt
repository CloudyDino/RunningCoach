package com.runningcoach.domain

import java.time.LocalDate

/**
 * What a plan meant its weeks to be, so the rules and checks judge it by that rather than by its bare volumes (SPEC
 * AC 178–184): its type, its down weeks (week indexes from the folder start), and the away stretches and dated limited
 * stretches it was built around.
 */
data class PlanIntent(
    val planType: PlanType = PlanType.RACE,
    val downWeekIndexes: Set<Int> = emptySet(),
    val awayStretches: List<DateStretch> = emptyList(),
    val limitedStretches: List<DateStretch> = emptyList(),
) {
    /**
     * The return window after each away stretch (SPEC AC 31–34). A stretch lying wholly in the lead-in that begins on
     * [startDate] has one only when it is 6 days long, the whole lead-in (AC 213).
     */
    fun returnWindows(startDate: LocalDate?): List<ReturnWindow> =
        awayStretches
            .filterNot { startDate != null && inLeadIn(it, startDate) && it.days < GradedReturn.LAYOFF_MIN_DAYS }
            .mapNotNull(GradedReturn::window)

    /**
     * The week indexes, from [folderStart], holding a day of an away stretch, a limited stretch or a return window: the
     * weeks built around time away, which the generator's own checks, down-week placement (AC 96) and the rules all
     * leave out. A weekday-limited date is none of these (AC 233).
     */
    fun heldWeekIndexes(
        folderStart: LocalDate,
        startDate: LocalDate?,
    ): Set<Int> {
        val days =
            (awayStretches + limitedStretches).map { it.first to it.last } + returnWindows(startDate).map { it.first to it.last }
        return days
            .flatMap { (first, last) -> weekIndexFrom(folderStart, first)..weekIndexFrom(folderStart, last) }
            .filter { it >= 0 }
            .toSet()
    }

    /**
     * The week indexes, from [folderStart], the rules leave out of their week-to-week comparisons (SPEC AC 180–182): each
     * down week and the week after it, and every [heldWeekIndexes] week.
     */
    fun exemptWeekIndexes(
        folderStart: LocalDate,
        startDate: LocalDate?,
    ): Set<Int> = downWeekIndexes + downWeekIndexes.map { it + 1 } + heldWeekIndexes(folderStart, startDate)

    companion object {
        val NONE = PlanIntent()

        /** Whether [stretch] lies wholly in the partial week from a non-Monday [startDate] to its Sunday. */
        private fun inLeadIn(
            stretch: DateStretch,
            startDate: LocalDate,
        ): Boolean {
            val fullWeek1 = mondayOnOrBefore(startDate).plusWeeks(1)
            return startDate != mondayOnOrBefore(startDate) && stretch.first >= startDate && stretch.last < fullWeek1
        }
    }
}
