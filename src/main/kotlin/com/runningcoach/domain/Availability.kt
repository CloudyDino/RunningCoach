package com.runningcoach.domain

import java.time.LocalDate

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

/** Resolves intervals.icu training availability (SPEC D12) from plain spans; read-only, nothing here is ever written. */
object Availabilities {
    /** [value] as intervals.icu spells it; a missing or unknown value is UNAVAILABLE (AC 9). */
    fun parse(value: String?): Availability = Availability.entries.firstOrNull { it.name == value } ?: Availability.UNAVAILABLE

    /**
     * [availability], with a LIMITED day whose non-empty [canTrainSports] names none of the [RUN_TYPES] counted as
     * UNAVAILABLE (AC 12).
     */
    fun effective(
        availability: Availability,
        canTrainSports: List<String>?,
    ): Availability =
        if (availability == Availability.LIMITED && !canTrainSports.isNullOrEmpty() && canTrainSports.none { it in RUN_TYPES }) {
            Availability.UNAVAILABLE
        } else {
            availability
        }

    /**
     * [date]'s availability: the most restrictive effective availability of the [spans] covering it, NORMAL when none
     * does (AC 11). A LIMITED day's cap is the smallest cap of the LIMITED spans covering it, none when none has one (AC 13).
     */
    fun resolve(
        spans: List<CalendarSpan>,
        date: LocalDate,
    ): DayAvailability {
        val covering = spans.filter { it.covers(date) }
        val availability = covering.maxOfOrNull { it.effectiveAvailability } ?: return DayAvailability.NORMAL
        val caps = covering.filter { it.effectiveAvailability == Availability.LIMITED }.mapNotNull { it.capSec }
        return day(availability, caps.minOrNull())
    }

    /** A day at [availability], keeping [capSec] only when it is LIMITED (AC 13). */
    fun day(
        availability: Availability,
        capSec: Int?,
    ): DayAvailability = DayAvailability(availability, capSec.takeIf { availability == Availability.LIMITED })

    /**
     * A limited day's [capSec] as the most a run that day may be, in [volumeUnit] (SPEC AC 51): whole minutes, floored,
     * or the distance at [eSlowSecPerMi], the slow edge of the plan's E band, floored to 0.1 mi.
     */
    fun capVolume(
        capSec: Int,
        volumeUnit: VolumeUnit,
        eSlowSecPerMi: Double,
    ): Double =
        when (volumeUnit) {
            VolumeUnit.TIME_SEC -> GradedReturn.floorToUnit(capSec.toDouble(), volumeUnit)
            VolumeUnit.DISTANCE_M -> GradedReturn.floorToUnit(capSec / eSlowSecPerMi * METERS_PER_MILE, volumeUnit)
        }

    /** Each date from [from] through [to] whose [resolve]d availability is not NORMAL. */
    fun resolveRange(
        spans: List<CalendarSpan>,
        from: LocalDate,
        to: LocalDate,
    ): Map<LocalDate, DayAvailability> =
        generateSequence(from) { it.plusDays(1) }
            .takeWhile { it <= to }
            .map { it to resolve(spans, it) }
            .filter { it.second.availability != Availability.NORMAL }
            .toMap()
}
