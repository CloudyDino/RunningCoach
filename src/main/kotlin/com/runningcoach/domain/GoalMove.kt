package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate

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

    /**
     * The line for [goalSec] after the stretch [stretch] (SPEC AC 214, 84), and the update it stores when it moves the
     * goal: moved from the goal before the layoff [stored] names when that layoff shares a day with [stretch], so the same
     * days never move the goal twice however the stretch's first or last day has shifted, else from [goalSec].
     */
    fun forStretch(
        goalSec: Int,
        stored: GoalBeforeLayoff?,
        stretch: DateStretch,
    ): Pair<GoalLine, GoalUpdate?> = forStretches(goalSec, stored, listOf(stretch))

    /**
     * [forStretch] over every one of [stretches] at once, as a realigned plan returns from them all (SPEC AC 148): moved
     * from the goal before the layoff [stored] names when it shares a day with any of them, and stored as moved for the
     * days from the first to the last of them. When [stored] names more days than these, all of theirs among them, the
     * goal was moved for them already, with others, and stays.
     */
    fun forStretches(
        goalSec: Int,
        stored: GoalBeforeLayoff?,
        stretches: List<DateStretch>,
    ): Pair<GoalLine, GoalUpdate?> {
        val first = stretches.minOf { it.first }.toKotlinLocalDate()
        val last = stretches.maxOf { it.last }.toKotlinLocalDate()
        // A goal moved at once for these days and more, as a realigned plan moves it for its layoff and the stretches it
        // adds, already allows for them: moving it again for these alone would undo the others' share (SPEC AC 148).
        if (stored != null &&
            stored.layoffStart <= first &&
            stored.layoffLast >= last &&
            (stored.layoffStart < first || stored.layoffLast > last)
        ) {
            return line(goalSec, goalSec, emptyList()) to null
        }
        val before =
            stored?.takeIf { s -> stretches.any { s.overlaps(it.first.toKotlinLocalDate(), it.last.toKotlinLocalDate()) } }?.goalSec
                ?: goalSec
        val line = line(goalSec, before, stretches.map { it.days })
        val from = { GoalBeforeLayoff(first, before, last) }
        return line to line.movedSec?.let { GoalUpdate(it, from()) }
    }
}
