package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/**
 * The plan's goal, [goalSec], from before the layoff of [layoffStart] through [layoffLast] moved it. Rule 0 moves the
 * goal from this one for any layoff overlapping those days, so neither accepting its card again nor a layoff whose
 * first or last day shifts (a run arriving late, a span added) ever moves the goal twice for the same days.
 */
data class GoalBeforeLayoff(
    val layoffStart: LocalDate,
    val goalSec: Int,
    val layoffLast: LocalDate = layoffStart,
) {
    /** Whether the layoff this goal was moved for shares a day with [first] through [last]. */
    fun overlaps(
        first: LocalDate,
        last: LocalDate,
    ): Boolean = layoffStart <= last && layoffLast >= first
}

/** What accepting a rule 0 goal card stores in the plan's record: the goal [goalSec], moved from [from]. */
data class GoalUpdate(
    val goalSec: Int,
    val from: GoalBeforeLayoff,
)
