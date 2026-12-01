package com.runningcoach.testing

import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.MethodBands
import com.runningcoach.domain.PlanGenerator
import com.runningcoach.domain.PlanRequest
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.PlannedWorkout
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.Zone
import com.runningcoach.domain.hasLabel
import com.runningcoach.domain.leaves
import com.runningcoach.domain.volume
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

/** Synthetic plan requests and plan measurements shared by the generator tests. */
object PlanFixtures {
    /** A Wednesday, so the default start is the following Monday. */
    val TODAY: LocalDate = LocalDate.of(2027, 3, 3)

    /** A 25:00 5 km, entered by hand. */
    val FIVE_K_ANCHOR = AnchorCandidate(AnchorSource.MANUAL, TODAY.minusDays(10), FIVE_K_M, 1500.0, null)

    /** A request whose race falls on [raceDay] of week [weeks] from the default start; [ceiling] null = generous. */
    fun request(
        method: TrainingMethod,
        weeks: Int = 12,
        runsPerWeek: Int = 5,
        unavailableDays: Set<DayOfWeek> = emptySet(),
        longRunDay: DayOfWeek = DayOfWeek.SUNDAY,
        raceDistanceM: Double = TEN_K_M,
        raceDay: DayOfWeek = DayOfWeek.SATURDAY,
        ceiling: Double? = Double.MAX_VALUE,
        anchor: AnchorCandidate? = FIVE_K_ANCHOR,
    ): PlanRequest {
        val start = PlanRequestValidator.defaultStartDate(TODAY)
        return PlanRequest(
            name = "Test Runner plan",
            method = method,
            anchor = anchor,
            raceDate = start.plusWeeks(weeks - 1L).with(TemporalAdjusters.nextOrSame(raceDay)),
            raceDistanceM = raceDistanceM,
            startDate = null,
            runsPerWeek = runsPerWeek,
            unavailableDays = unavailableDays,
            longRunDay = longRunDay,
            volumeCeiling = ceiling,
            today = TODAY,
        )
    }

    fun minimumCeiling(request: PlanRequest): Double = PlanGenerator.minimumCeiling(okSpec(request.copy(volumeCeiling = Double.MAX_VALUE)))

    /** The plan for [request] with its ceiling set to [ceilingFactor] × the plan's minimum ceiling. */
    fun plan(
        request: PlanRequest,
        ceilingFactor: Double,
    ): GeneratedPlan = PlanGenerator.generate(okSpec(request.copy(volumeCeiling = minimumCeiling(request) * ceilingFactor)))

    private fun okSpec(request: PlanRequest) =
        when (val v = PlanRequestValidator.validate(request)) {
            is PlanValidation.Ok -> v.spec
            else -> error("Expected a valid request, got $v")
        }

    /** A leaf's zone as the Step 1.5 classifier reads it: strides by label, else by exact band. */
    fun zoneOf(
        leaf: LeafStep,
        bands: MethodBands,
    ): Zone? = if (leaf.hasLabel(StepLabels.STRIDES)) Zone.STRIDE else leaf.pace?.let(bands::zoneOf)

    /** Volume in [unit] of [workout]'s leaves in [zone]. */
    fun zoneVolume(
        workout: PlannedWorkout,
        zone: Zone,
        bands: MethodBands,
        unit: VolumeUnit,
    ): Double = WorkoutDoc(workout.steps).leaves().filter { zoneOf(it, bands) == zone }.sumOf { it.volume(unit) }

    fun leaves(workout: PlannedWorkout): List<LeafStep> = WorkoutDoc(workout.steps).leaves()
}
