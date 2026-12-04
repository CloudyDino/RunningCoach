package com.runningcoach.domain

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * A maximal run of days, [first] through [last], at [availability]: UNAVAILABLE for an away stretch, LIMITED for limited
 * days with an equal [capSec]. [vPre], when set, is the stretch's pre-break volume in place of SPEC AC 35's, as
 * realignment knows it (AC 135); records never store it.
 */
data class AwayStretch(
    val first: LocalDate,
    val last: LocalDate,
    val availability: Availability,
    val capSec: Int? = null,
    val vPre: Double? = null,
) {
    /** [first] through [last], for the day count and the return window. */
    val dates: DateStretch get() = DateStretch(first, last)
}

/**
 * What a plan meant its weeks to be, so the rules and checks judge it by that rather than by its bare volumes (SPEC
 * AC 178–184): its down weeks (week indexes from the folder start), away stretches and LIMITED spans, run pattern and
 * the progression levels of full weeks 1..B with the level before week 1. A plan record stores the same.
 */
data class PlanIntent(
    val downWeekEvery: Int? = null,
    val downWeekIndexes: Set<Int> = emptySet(),
    val awayStretches: List<AwayStretch> = emptyList(),
    val runDays: List<DayOfWeek> = emptyList(),
    val longRunDay: DayOfWeek? = null,
    val limitedWeekdays: Map<DayOfWeek, Int?> = emptyMap(),
    val weekLevels: List<Double>? = null,
    val levelBeforeWeek1: Double? = null,
) {
    /**
     * The return window after each away stretch (SPEC AC 31–34). A stretch lying wholly in the lead-in that begins on
     * [startDate] has one only when it is 6 days long, the whole lead-in (AC 213); LIMITED stretches have none (AC 38).
     */
    fun returnWindows(startDate: LocalDate?): List<ReturnWindow> =
        awayStretches
            .filter { it.availability == Availability.UNAVAILABLE }
            .filterNot { startDate != null && inLeadIn(it, startDate) && it.dates.days < GradedReturn.LAYOFF_MIN_DAYS }
            .mapNotNull { GradedReturn.window(it.dates) }

    /**
     * The week indexes, from [folderStart], the rules leave out of their week-to-week comparisons (SPEC AC 180–182): each
     * down week and the week after it, and every week holding a day of an away stretch, a LIMITED span or a return
     * window. A weekday-limited date alone exempts nothing (AC 233).
     */
    fun exemptWeekIndexes(
        folderStart: LocalDate,
        startDate: LocalDate?,
    ): Set<Int> {
        val days = awayStretches.map { it.first..it.last } + returnWindows(startDate).map { it.first..it.last }
        val held =
            days.flatMap { range ->
                weekIndex(folderStart, range.start)..weekIndex(folderStart, range.endInclusive)
            }
        return (downWeekIndexes + downWeekIndexes.map { it + 1 } + held).filter { it >= 0 }.toSet()
    }

    companion object {
        val NONE = PlanIntent()

        private const val DAYS_PER_WEEK = 7L

        /** Whether [stretch] lies wholly in the partial week from a non-Monday [startDate] to its Sunday. */
        private fun inLeadIn(
            stretch: AwayStretch,
            startDate: LocalDate,
        ): Boolean {
            val fullWeek1 = mondayOnOrBefore(startDate).plusWeeks(1)
            return startDate != mondayOnOrBefore(startDate) && stretch.first >= startDate && stretch.last < fullWeek1
        }

        private fun weekIndex(
            folderStart: LocalDate,
            date: LocalDate,
        ): Int = Math.floorDiv(ChronoUnit.DAYS.between(folderStart, date), DAYS_PER_WEEK).toInt()
    }
}
