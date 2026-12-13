package com.runningcoach.domain

import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate

/**
 * What the user asked for; [startDate] null means the default start, [volumeCeiling] is in the method's unit.
 * [basis] holds the athlete volumes the progression builds from, in the method's unit too (SPEC AC 40, 43, 56, 150):
 * its current volume is the one typed when [ProgressionBasis.currentVolumeEdited], else the computed one, and its recent
 * longest run is likewise the typed value or computed history.
 * [goalTimeSec] is the optional race goal, which only the plan's record keeps (SPEC AC 83). [downWeekEvery] is the down-week interval N, null for Off (AC 87).
 * [availability] is each plan date's resolved availability (SPEC AC 24); [limitedWeekdays] are the run pattern's LIMITED
 * weekdays, each with its cap in seconds or null for none (AC 58). The [goal] says what the plan builds toward, with
 * what its type needs (SPEC AC 110, 122–128).
 */
data class PlanRequest(
    val name: String,
    val method: TrainingMethod,
    val anchor: AnchorCandidate?,
    val goal: PlanGoalInput,
    val startDate: LocalDate?,
    val runsPerWeek: Int,
    val unavailableDays: Set<DayOfWeek>,
    val longRunDay: DayOfWeek,
    val volumeCeiling: Double?,
    val today: LocalDate,
    val basis: ProgressionBasis = ProgressionBasis(),
    val goalTimeSec: Int? = null,
    val downWeekEvery: Int? = null,
    val availability: PlanAvailability = PlanAvailability.NONE,
    val limitedWeekdays: Map<DayOfWeek, Int?> = emptyMap(),
    /** The unit the plan is written in, the athlete's display unit (QA-6). */
    val distanceUnit: DistanceUnit = DistanceUnit.MI,
    /** Whether the selected VDOT is projected from future planned quality training, not a measured result. */
    val anchorProjected: Boolean = false,
)
