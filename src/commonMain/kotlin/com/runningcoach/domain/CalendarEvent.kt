package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/**
 * A calendar event covering [date] through [lastDate] inclusive; plan events carry the folder and workout they were
 * applied from.
 */
data class CalendarEvent(
    val id: Long,
    val category: String,
    val date: LocalDate,
    val name: String,
    val planFolderId: Long?,
    val planWorkoutId: Long?,
    val lastDate: LocalDate = date,
    val description: String? = null,
    /** intervals.icu `training_availability`, as sent; null when the event has none. */
    val trainingAvailability: String? = null,
    val maxTrainingTimeSec: Int? = null,
    val canTrainSports: List<String>? = null,
    val type: String? = null,
    val distanceM: Double? = null,
    val distanceTargetM: Double? = null,
    val doc: WorkoutDoc? = null,
    val externalId: String? = null,
) {
    companion object {
        /** [category] of a planned workout, as intervals.icu spells it. */
        const val WORKOUT = "WORKOUT"

        /** [category] of the athlete's goal races, in priority order, as intervals.icu spells them (SPEC AC 150). */
        const val RACE_A = "RACE_A"
        const val RACE_B = "RACE_B"
        const val RACE_C = "RACE_C"
    }
}
