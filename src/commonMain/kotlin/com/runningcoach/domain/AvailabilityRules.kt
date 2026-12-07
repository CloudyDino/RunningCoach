package com.runningcoach.domain

/** Availability interpretation shared by calendar and plan inputs. */
object AvailabilityRules {
    /** A missing or unknown intervals.icu availability is UNAVAILABLE (AC 9). */
    fun parse(value: String?): Availability = Availability.entries.firstOrNull { it.name == value } ?: Availability.UNAVAILABLE

    /** A LIMITED day with a non-empty sports list containing no running sport is UNAVAILABLE (AC 12). */
    fun effective(
        availability: Availability,
        canTrainSports: List<String>?,
    ): Availability =
        if (availability == Availability.LIMITED && !canTrainSports.isNullOrEmpty() && canTrainSports.none { it in RUN_TYPES }) {
            Availability.UNAVAILABLE
        } else {
            availability
        }

    /** Keep a training-time cap only on a LIMITED day (AC 13). */
    fun day(
        availability: Availability,
        capSec: Int?,
    ): DayAvailability = DayAvailability(availability, capSec.takeIf { availability == Availability.LIMITED })
}
