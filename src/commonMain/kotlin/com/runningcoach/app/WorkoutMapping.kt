package com.runningcoach.app

import com.runningcoach.data.PaceTargetDto
import com.runningcoach.data.StepDto
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.data.WorkoutDto
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_KM
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.WorkoutDoc
import kotlin.math.abs
import kotlin.math.roundToInt

/** Maps server-parsed workout steps, retaining unread pace units for verification. */
internal object WorkoutMapping {
    private val PACE_UNITS = Regex("""^secs?/(\d+(?:\.\d+)?)?\s*(km|mi|m|y|yd)$""", RegexOption.IGNORE_CASE)
    private const val METERS_PER_YARD = 0.9144
    private val PACE_UNIT_METRES =
        mapOf("km" to METERS_PER_KM, "mi" to METERS_PER_MILE, "m" to 1.0, "y" to METERS_PER_YARD, "yd" to METERS_PER_YARD)
    private const val KM_GRID_M = 100.0
    private const val KM_GRID_TOLERANCE_M = 0.5

    fun workout(dto: WorkoutDto): PlanWorkout =
        PlanWorkout(
            id = dto.id,
            folderId = requireNotNull(dto.folderId) { "Workout ${dto.id} has no folder_id" },
            day = dto.day ?: 0,
            name = dto.name.orEmpty(),
            description = dto.description,
            doc = doc(dto.workoutDoc),
        )

    fun doc(
        dto: WorkoutDocDto?,
        singlePaces: Boolean = false,
    ): WorkoutDoc? = dto?.let { WorkoutDoc(it.steps.map { step -> node(step, singlePaces) }) }

    private fun node(
        step: StepDto,
        singlePaces: Boolean,
    ): StepNode =
        if (step.reps != null) RepeatBlock(step.reps, step.steps.orEmpty().map { leaf(it, singlePaces) }) else leaf(step, singlePaces)

    /** A paced read-back may have both amounts with no indication of which was written. */
    private fun leaf(
        step: StepDto,
        singlePaces: Boolean,
    ): LeafStep {
        val pace = pace(step, singlePaces)
        val target = step.pace
        val set = target != null && (target.start != null || target.end != null || (singlePaces && target.value != null))
        return LeafStep(
            label = step.text,
            durationSec = step.duration?.roundToInt(),
            distanceM = step.distance,
            distanceUnit = step.distance?.takeIf { step.duration == null }?.let(::distanceUnit),
            pace = pace,
            intensity = StepIntensity.entries.firstOrNull { it.wire == step.intensity } ?: StepIntensity.ACTIVE,
            unreadPaceUnits = target?.takeIf { pace == null && set }?.let { it.units ?: "(none)" },
            statedPace = singleValue(target).takeIf { singlePaces && pace != null },
        )
    }

    /** A distance close to a whole 100 m is treated as kilometres; other distances as miles. */
    private fun distanceUnit(distanceM: Double): DistanceUnit {
        val offGrid = abs(distanceM - (distanceM / KM_GRID_M).roundToInt() * KM_GRID_M)
        return if (offGrid <= KM_GRID_TOLERANCE_M) DistanceUnit.KM else DistanceUnit.MI
    }

    private fun pace(
        step: StepDto,
        singlePaces: Boolean,
    ): PaceBand? {
        val target = step.pace ?: return null
        val perMile = target.units?.let(::secondsPerMileFactor) ?: return null
        val bounds = listOfNotNull(target.start, target.end).map { it * perMile }
        val single = singleValue(target)?.takeIf { singlePaces }
        return when {
            bounds.isNotEmpty() -> PaceBand(bounds.min(), bounds.max())
            single != null -> PaceBand(single * (1 - SINGLE_PACE_SPREAD), single * (1 + SINGLE_PACE_SPREAD))
            else -> null
        }
    }

    private fun singleValue(target: PaceTargetDto?): Double? {
        if (target == null || target.start != null || target.end != null) return null
        val perMile = target.units?.let(::secondsPerMileFactor) ?: return null
        return target.value?.let { it * perMile }
    }

    const val SINGLE_PACE_SPREAD = 0.01

    fun secondsPerMileFactor(units: String): Double? {
        val match = PACE_UNITS.matchEntire(units.trim()) ?: return null
        val count = match.groupValues[1].ifEmpty { "1" }.toDouble()
        val metres = count * (PACE_UNIT_METRES[match.groupValues[2].lowercase()] ?: return null)
        return if (metres > 0) METERS_PER_MILE / metres else null
    }
}
