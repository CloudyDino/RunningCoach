package com.runningcoach.domain

import kotlinx.datetime.DayOfWeek

/** How a Base or Maintenance plan is realigned (SPEC AC 141): its workouts moved later, or rebuilt from today. */
enum class RealignOption { SHIFT_LATER, REBUILD }

/**
 * What an applied plan's record says it was built from, beyond what the analysis reads (SPEC AC 134, 143): its race
 * distance (null without a race), run days, long-run day, peak ceiling and down-week interval (null: Off), and the
 * athlete's past-year peak week it was built under ([buildPeakWeek], 0.0 for none; null in a record from before it was
 * stored, too-hard COR-1).
 */
data class RealignInput(
    val raceDistanceM: Double?,
    val runDays: Set<DayOfWeek>,
    val longRunDay: DayOfWeek,
    val peakCeiling: Double?,
    val downWeekEvery: Int?,
    val buildPeakWeek: Double? = null,
)

/** Whether this kind of plan may offer realignment for the current athlete. */
internal fun realignable(
    type: PlanType,
    revisable: Revisable,
): Boolean = revisable == Revisable.YES && type != PlanType.POST_RACE
