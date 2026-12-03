package com.runningcoach.domain

/** A goal line for time away: [text] as cards show it, and [movedSec] the moved goal, null unless the goal moves. */
data class GoalLine(
    val text: String,
    val movedSec: Int?,
)

/**
 * How time away moves a race goal (Daniels' Running Formula ch. 9): 1% per full week missed, from the goal before the
 * time away; past four weeks, choose a new race instead (SPEC D6).
 */
object GoalMove {
    /** A stretch longer than this calls for a new race rather than a moved goal. */
    const val NEW_RACE_AFTER_DAYS = 28

    private const val DAYS_PER_WEEK = 7
    private const val PERCENT = 100

    fun weeksAway(stretchDays: Int): Int = stretchDays / DAYS_PER_WEEK

    /** [beforeSec] slowed 1% per week of [weeks], rounded half-up to the whole second. */
    fun movedSec(
        beforeSec: Int,
        weeks: Int,
    ): Int {
        // In Long, so no stored goal, however large, overflows the multiplication.
        return ((beforeSec.toLong() * (PERCENT + weeks) + PERCENT / 2) / PERCENT).toInt()
    }

    /**
     * The line for [goalSec], moved from [beforeSec] by the full weeks of each stretch of [stretchDays] that is a layoff
     * (6–28 days); any stretch past [NEW_RACE_AFTER_DAYS] asks for a new race instead.
     */
    fun line(
        goalSec: Int,
        beforeSec: Int,
        stretchDays: List<Int>,
    ): GoalLine {
        val goal = "Goal ${formatDuration(goalSec.toLong())}"
        if (stretchDays.any { it > NEW_RACE_AFTER_DAYS }) return GoalLine("$goal: choose a new race", null)
        val weeks = stretchDays.filter { it >= GradedReturn.LAYOFF_MIN_DAYS }.sumOf(::weeksAway)
        val moved = movedSec(beforeSec, weeks)
        return if (moved == goalSec) GoalLine("$goal stays", null) else GoalLine("$goal → ${formatDuration(moved.toLong())}", moved)
    }
}
