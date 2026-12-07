package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.daysUntil
import kotlinx.datetime.plus

/** How the days after an away stretch or a layoff are run (SPEC D4, D5). */
enum class ReturnKind { NONE, EASY_ONLY, HALVES, THIRDS }

/** The return window after [stretch]: as many days as the stretch, from the day after it. */
data class ReturnWindow(
    val stretch: DateStretch,
) {
    val kind: ReturnKind get() = GradedReturn.kind(stretch.days)
    val first: LocalDate get() = stretch.last.plus(1, DateTimeUnit.DAY)
    val last: LocalDate get() = stretch.last.plus(stretch.days, DateTimeUnit.DAY)

    fun covers(date: LocalDate): Boolean = date in first..last

    /** [date]'s day of the window, 1 on [first]. */
    fun dayNumber(date: LocalDate): Int = first.daysUntil(date) + 1
}

/**
 * The graded return after time away, shared by rule 0, the generator, the Away card and realignment so a layoff gets
 * the same caps from each (SPEC "Shared function"): easy-only after 3–5 days, halves at 50% then 75% after 6–28 days,
 * thirds at 33%, 50% then 75% after more (Daniels' Running Formula ch. 9).
 */
object GradedReturn {
    /** The shortest stretch whose return is easy running only. */
    const val EASY_ONLY_MIN_DAYS = 3

    /** The shortest stretch that is a layoff, with capped return runs. */
    const val LAYOFF_MIN_DAYS = 6

    /** A stretch longer than this returns in thirds. */
    const val THIRDS_AFTER_DAYS = 28

    // Shares of the pre-break week, by part of the window; a Post-race recovery maps the last two onto its days.
    private const val THIRD_SHARE = 0.33
    internal const val HALF_SHARE = ReturnShares.HALF
    internal const val THREE_QUARTER_SHARE = ReturnShares.THREE_QUARTERS

    private const val HALVES = 2
    private const val THIRDS = 3

    fun kind(stretchDays: Int): ReturnKind =
        when {
            stretchDays < EASY_ONLY_MIN_DAYS -> ReturnKind.NONE
            stretchDays < LAYOFF_MIN_DAYS -> ReturnKind.EASY_ONLY
            stretchDays <= THIRDS_AFTER_DAYS -> ReturnKind.HALVES
            else -> ReturnKind.THIRDS
        }

    /** The return window after [stretch]; null for a stretch too short to have one (1–2 days). */
    fun window(stretch: DateStretch): ReturnWindow? = ReturnWindow(stretch).takeIf { it.kind != ReturnKind.NONE }

    /**
     * The share of the pre-break week a run on [date] may take: halves split at day ⌈d/2⌉, thirds at ⌈d/3⌉ and ⌈2d/3⌉.
     * Null outside the window and in an easy-only window, whose runs keep their volume.
     */
    fun share(
        window: ReturnWindow,
        date: LocalDate,
    ): Double? {
        if (!window.covers(date)) return null
        val day = window.dayNumber(date)
        val d = window.stretch.days
        return when (window.kind) {
            ReturnKind.NONE, ReturnKind.EASY_ONLY -> null
            ReturnKind.HALVES -> if (day <= ceilDiv(d, HALVES)) HALF_SHARE else THREE_QUARTER_SHARE
            ReturnKind.THIRDS ->
                when {
                    day <= ceilDiv(d, THIRDS) -> THIRD_SHARE
                    day <= ceilDiv(2 * d, THIRDS) -> HALF_SHARE
                    else -> THREE_QUARTER_SHARE
                }
        }
    }

    /**
     * The most a run on [date] may be, in whole [ProgressionRule.roundingUnit]s of the plan's [distanceUnit]: [vPre] × its
     * [share] ÷ [runsPerWeek], floored ([ProgressionRule.wholeUnits]); null with no share.
     */
    fun cap(
        window: ReturnWindow,
        date: LocalDate,
        vPre: Double,
        runsPerWeek: Int,
        volumeUnit: VolumeUnit,
        distanceUnit: DistanceUnit,
    ): Int? = share(window, date)?.let { cap(it, vPre, runsPerWeek, volumeUnit, distanceUnit) }

    /**
     * The most a run with [share] of the pre-break week may be, in whole units of the plan's [distanceUnit]: [vPre] ×
     * [share] ÷ [runsPerWeek], floored.
     */
    fun cap(
        share: Double,
        vPre: Double,
        runsPerWeek: Int,
        volumeUnit: VolumeUnit,
        distanceUnit: DistanceUnit,
    ): Int = ProgressionRule.wholeUnits(vPre * share / runsPerWeek, volumeUnit, distanceUnit)

    /**
     * V_pre for a stretch beginning in week [stretchWeek] (SPEC AC 35): the volume, in [volumes] by week index, of the last
     * week before it that is not one of the [heldWeeks]; null with none, for the caller's fallback. The generator, the
     * Away card and realignment each pass their own week volumes, a down week's standing for the week it replaced.
     */
    fun vPre(
        volumes: Map<Int, Double>,
        stretchWeek: Int,
        heldWeeks: Set<Int>,
    ): Double? = volumes.filterKeys { it < stretchWeek && it !in heldWeeks }.maxByOrNull { it.key }?.value

    /** Whether a run on [date] may carry strides: only in the last third of a thirds window. */
    fun stridesAllowed(
        window: ReturnWindow,
        date: LocalDate,
    ): Boolean = window.kind == ReturnKind.THIRDS && share(window, date) == THREE_QUARTER_SHARE

    private fun ceilDiv(
        value: Int,
        divisor: Int,
    ): Int = value / divisor + if (value % divisor > 0) 1 else 0
}
