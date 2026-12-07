package com.runningcoach.domain

/** How far a day is open to training; the ordinal order is restrictiveness, so the most restrictive is the largest. */
enum class Availability { NORMAL, LIMITED, UNAVAILABLE }

/** A date's resolved availability; [capSec] is the day's training-time cap, set only when LIMITED with a cap. */
data class DayAvailability(
    val availability: Availability,
    val capSec: Int? = null,
) {
    companion object {
        val NORMAL = DayAvailability(Availability.NORMAL)
    }
}
