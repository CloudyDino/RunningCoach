package com.runningcoach.domain

/** Where a week sits on the plan's volume curve (SPEC AC 144). */
enum class PlanPhaseName { BASE, BUILD, PEAK, TAPER }

/**
 * One plan week: [index] is its offset in weeks from the folder start, [fullWeek] its full-week number (week 1
 * is the first; null with a null [phase] for the partial lead-in week), [volume] its total in the method's unit, race
 * included. [downWeek] marks a placed down week (SPEC AC 100).
 */
data class PlannedWeek(
    val index: Int,
    val fullWeek: Int?,
    val phase: PlanPhaseName?,
    val downWeek: Boolean = false,
    val volume: Double,
)
