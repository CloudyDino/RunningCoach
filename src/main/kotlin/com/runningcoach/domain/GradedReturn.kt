package com.runningcoach.domain

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.floor

/** How the days after an away stretch or a layoff are run (SPEC D4, D5). */
enum class ReturnKind { NONE, EASY_ONLY, HALVES, THIRDS }

/** The return window after [stretch]: as many days as the stretch, from the day after it. */
data class ReturnWindow(
    val stretch: DateStretch,
) {
    val kind: ReturnKind get() = GradedReturn.kind(stretch.days)
    val first: LocalDate get() = stretch.last.plusDays(1)
    val last: LocalDate get() = stretch.last.plusDays(stretch.days.toLong())

    fun covers(date: LocalDate): Boolean = date in first..last

    /** [date]'s day of the window, 1 on [first]. */
    fun dayNumber(date: LocalDate): Int = ChronoUnit.DAYS.between(first, date).toInt() + 1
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

    // Shares of the pre-break week, by part of the window.
    private const val THIRD_SHARE = 0.33
    private const val HALF_SHARE = 0.50
    private const val THREE_QUARTER_SHARE = 0.75

    private const val HALVES = 2
    private const val THIRDS = 3

    // Daniels runs are capped to a tenth of a mile, Singles runs to a whole minute.
    private const val TENTHS_PER_MILE = 10

    // Keeps a cap that is a whole unit in exact arithmetic from flooring one unit short.
    private const val FLOOR_SLACK = 1e-9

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
            ReturnKind.HALVES -> if (day <= Math.ceilDiv(d, HALVES)) HALF_SHARE else THREE_QUARTER_SHARE
            ReturnKind.THIRDS ->
                when {
                    day <= Math.ceilDiv(d, THIRDS) -> THIRD_SHARE
                    day <= Math.ceilDiv(2 * d, THIRDS) -> HALF_SHARE
                    else -> THREE_QUARTER_SHARE
                }
        }
    }

    /** The unit a return run is capped in: 0.1 mi, or a whole minute. */
    fun unit(volumeUnit: VolumeUnit): Double =
        when (volumeUnit) {
            VolumeUnit.DISTANCE_M -> METERS_PER_MILE / TENTHS_PER_MILE
            VolumeUnit.TIME_SEC -> SECONDS_PER_MINUTE.toDouble()
        }

    fun floorToUnit(
        volume: Double,
        volumeUnit: VolumeUnit,
    ): Double {
        val unit = unit(volumeUnit)
        return floor(volume / unit + FLOOR_SLACK) * unit
    }

    /** The most a run on [date] may be: [vPre] × its [share] ÷ [runsPerWeek], floored to the [unit]; null with no share. */
    fun cap(
        window: ReturnWindow,
        date: LocalDate,
        vPre: Double,
        runsPerWeek: Int,
        volumeUnit: VolumeUnit,
    ): Double? = share(window, date)?.let { cap(it, vPre, runsPerWeek, volumeUnit) }

    /** The most a run with [share] of the pre-break week may be: [vPre] × [share] ÷ [runsPerWeek], floored to the [unit]. */
    fun cap(
        share: Double,
        vPre: Double,
        runsPerWeek: Int,
        volumeUnit: VolumeUnit,
    ): Double = floorToUnit(vPre * share / runsPerWeek, volumeUnit)

    /** Whether a run on [date] may carry strides: only in the last third of a thirds window. */
    fun stridesAllowed(
        window: ReturnWindow,
        date: LocalDate,
    ): Boolean = window.kind == ReturnKind.THIRDS && share(window, date) == THREE_QUARTER_SHARE
}
