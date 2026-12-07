package com.runningcoach.domain

/**
 * A plan's progression level before full week 1 ([beforeWeek1]) and of each full week ([weeks]), in its method's unit.
 * A revised plan whose lead-in is the rest of a calendar week the replaced plan held to a level stores that level as
 * [leadIn], which its lead-in is held to whole, rising from [beforeLeadIn] (SPEC AC 219–221); without one a lead-in is
 * held to full week 1's level for the runs it has.
 */
data class WeekLevels(
    val beforeWeek1: Double,
    val weeks: List<Double>,
    val leadIn: Double? = null,
    val beforeLeadIn: Double? = null,
)
