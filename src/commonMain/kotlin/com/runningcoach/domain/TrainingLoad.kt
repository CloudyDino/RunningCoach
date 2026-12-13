package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.daysUntil
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlin.math.pow

/** Intervals.icu pace-load model inputs and a runner-specific calibration derived from completed activities. */
data class TrainingLoadCalibration(
    val scale: Double,
    val sampleCount: Int,
    val medianAbsoluteErrorPercent: Double?,
) {
    val calibrated: Boolean get() = sampleCount >= MIN_CALIBRATION_RUNS

    companion object {
        const val MIN_CALIBRATION_RUNS = 3
    }
}

/** One workout's unscaled pace-load estimate and the value after athlete calibration. */
data class WorkoutLoadEstimate(
    val rawLoad: Double,
    val load: Double,
)

/** One day of estimated fitness, fatigue and planned pace-load. */
data class FitnessProjectionDay(
    val date: kotlinx.datetime.LocalDate,
    val fitness: Double,
    val fatigue: Double,
    val load: Double,
) {
    val form: Double get() = fitness - fatigue
}

/**
 * Pace-based load, in the same TSS-style units as intervals.icu: hours × intensity factor squared × 100.
 *
 * A step's intensity factor is its threshold pace divided by its target pace. Distance steps derive duration from
 * distance and target pace; time steps use their stated duration. Repeat steps are expanded in execution order.
 */
object TrainingLoad {
    fun estimate(
        steps: List<StepNode>,
        thresholdPaceSecPerMi: Double,
        scale: Double = 1.0,
    ): WorkoutLoadEstimate {
        val raw = rawLoad(steps, thresholdPaceSecPerMi)
        val safeScale = scale.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        return WorkoutLoadEstimate(raw, raw * safeScale)
    }

    /** Robust athlete-specific scale; fewer than three valid runs deliberately stay uncalibrated. */
    fun calibrate(
        runs: List<RunActivity>,
        thresholdPaceSecPerMi: Double,
    ): TrainingLoadCalibration {
        if (!thresholdPaceSecPerMi.isFinite() || thresholdPaceSecPerMi <= 0.0) {
            return TrainingLoadCalibration(1.0, 0, null)
        }
        val pairs =
            runs.mapNotNull { run ->
                val actual = run.icuTrainingLoad?.takeIf { it.isFinite() && it > 0.0 } ?: return@mapNotNull null
                val distance = run.distanceM?.takeIf { it.isFinite() && it > 0.0 } ?: return@mapNotNull null
                val duration = run.movingTimeSec?.takeIf { it > 0 } ?: return@mapNotNull null
                val paceSecPerMi = duration / (distance / METERS_PER_MILE)
                val raw = paceLoad(duration.toDouble(), paceSecPerMi, thresholdPaceSecPerMi)
                if (raw <= 0.0 || !raw.isFinite()) return@mapNotNull null
                raw to actual
            }
        if (pairs.size < TrainingLoadCalibration.MIN_CALIBRATION_RUNS) {
            return TrainingLoadCalibration(1.0, 0, null)
        }
        val scale = median(pairs.map { (raw, actual) -> actual / raw })
        val errors =
            pairs.map { (raw, actual) ->
                (raw * scale - actual).let { kotlin.math.abs(it) / actual * 100.0 }
            }
        return TrainingLoadCalibration(scale, pairs.size, median(errors))
    }

    private fun rawLoad(
        steps: List<StepNode>,
        thresholdPaceSecPerMi: Double,
    ): Double {
        if (!thresholdPaceSecPerMi.isFinite() || thresholdPaceSecPerMi <= 0.0) return 0.0
        return steps.sumOf { node ->
            when (node) {
                is LeafStep -> leafLoad(node, thresholdPaceSecPerMi)
                is RepeatBlock -> node.steps.sumOf { leafLoad(it, thresholdPaceSecPerMi) } * node.reps.coerceAtLeast(0)
            }
        }
    }

    private fun leafLoad(
        step: LeafStep,
        thresholdPaceSecPerMi: Double,
    ): Double {
        val pace = step.statedPace ?: step.pace?.midSecPerMi
        val durationSec =
            when (val amount = step.statedAmount) {
                is StepAmount.Distance ->
                    pace?.takeIf { it.isFinite() && it > 0.0 }?.let { amount.meters / METERS_PER_MILE * it }
                        ?: step.durationSec?.toDouble()
                is StepAmount.Time -> amount.seconds.toDouble()
                null -> step.durationSec?.toDouble()
            }?.takeIf { it.isFinite() && it > 0.0 } ?: return 0.0
        val intensity = pace?.takeIf { it.isFinite() && it > 0.0 }?.let { thresholdPaceSecPerMi / it } ?: 1.0
        return durationSec / SECONDS_PER_HOUR * intensity.pow(2) * PACE_LOAD_SCALE
    }

    private fun paceLoad(
        durationSec: Double,
        paceSecPerMi: Double,
        thresholdPaceSecPerMi: Double,
    ): Double {
        val intensity = thresholdPaceSecPerMi / paceSecPerMi
        return durationSec / SECONDS_PER_HOUR * intensity.pow(2) * PACE_LOAD_SCALE
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2.0
    }

    private const val PACE_LOAD_SCALE = 100.0
}

/** Exponentially smoothed CTL/ATL estimates; initial values use intervals.icu or projected calendar-run loads. */
object FitnessProjection {
    const val CTL_DAYS = 42.0
    const val ATL_DAYS = 7.0

    /**
     * Selects the projected value on the day before a future plan, or today's value when the plan starts today or earlier.
     * Missing values use [projectedLoads] after the latest complete pair when supplied; otherwise they decay without
     * training. No history defaults to zero, with projected loads still applied when supplied.
     */
    fun startingValues(
        records: List<WellnessRecord>,
        today: kotlinx.datetime.LocalDate,
        startDate: kotlinx.datetime.LocalDate,
        wellnessAvailable: Boolean = true,
        projectedLoads: Map<kotlinx.datetime.LocalDate, Double>? = null,
    ): FitnessStartValues {
        val projectionDate = if (startDate > today) startDate.minus(1, kotlinx.datetime.DateTimeUnit.DAY) else today

        fun values(record: WellnessRecord): Pair<Double, Double>? {
            val fitness = record.values["ctl"]?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
            val fatigue = record.values["atl"]?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
            return fitness to fatigue
        }

        records
            .asSequence()
            .filter { it.date == projectionDate }
            .mapNotNull { record -> values(record)?.let { record.date to it } }
            .lastOrNull()
            ?.let { (date, pair) ->
                val source = if (date > today) FitnessStartSource.PROJECTED else FitnessStartSource.TODAY
                return FitnessStartValues(date, pair.first, pair.second, source)
            }

        val latest =
            records
                .asSequence()
                .filter { it.date <= projectionDate }
                .mapNotNull { record -> values(record)?.let { record.date to it } }
                .maxByOrNull { it.first }
        if (projectedLoads != null) {
            val anchor =
                latest ?: (today.minus(1, kotlinx.datetime.DateTimeUnit.DAY) to (0.0 to 0.0))
            val projected =
                project(
                    startDate = anchor.first.plus(1, kotlinx.datetime.DateTimeUnit.DAY),
                    endDate = projectionDate,
                    anchorDate = anchor.first,
                    startingFitness = anchor.second.first,
                    startingFatigue = anchor.second.second,
                    dailyLoads = projectedLoads,
                ).last()
            return FitnessStartValues(
                projectionDate,
                projected.fitness,
                projected.fatigue,
                when {
                    latest != null -> FitnessStartSource.PROJECTED_RUNS
                    wellnessAvailable -> FitnessStartSource.PROJECTED_RUNS_NO_HISTORY
                    else -> FitnessStartSource.PROJECTED_RUNS_UNAVAILABLE
                },
            )
        }
        if (latest == null) {
            val source = if (wellnessAvailable) FitnessStartSource.NO_HISTORY else FitnessStartSource.UNAVAILABLE
            return FitnessStartValues(projectionDate, 0.0, 0.0, source)
        }

        val days = latest.first.daysUntil(projectionDate).coerceAtLeast(0)
        return FitnessStartValues(
            projectionDate,
            decay(latest.second.first, days, CTL_DAYS),
            decay(latest.second.second, days, ATL_DAYS),
            FitnessStartSource.DECAYED,
        )
    }

    /** Starts with an anchor pair, applies each day's total workout load, and returns every date through [endDate]. */
    fun project(
        startDate: kotlinx.datetime.LocalDate,
        endDate: kotlinx.datetime.LocalDate,
        anchorDate: kotlinx.datetime.LocalDate,
        startingFitness: Double,
        startingFatigue: Double,
        dailyLoads: Map<kotlinx.datetime.LocalDate, Double>,
    ): List<FitnessProjectionDay> {
        if (endDate < anchorDate) return emptyList()
        val result = mutableListOf(FitnessProjectionDay(anchorDate, startingFitness, startingFatigue, 0.0))
        var date = anchorDate
        var fitness = startingFitness
        var fatigue = startingFatigue
        while (date < endDate) {
            date = date.plus(1, kotlinx.datetime.DateTimeUnit.DAY)
            val load = if (date >= startDate) dailyLoads[date]?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0 else 0.0
            fitness = update(fitness, load, CTL_DAYS)
            fatigue = update(fatigue, load, ATL_DAYS)
            result += FitnessProjectionDay(date, fitness, fatigue, load)
        }
        return result
    }

    private fun update(
        value: Double,
        load: Double,
        days: Double,
    ): Double = value + (load - value) * (1.0 - kotlin.math.exp(-1.0 / days))

    private fun decay(
        value: Double,
        days: Int,
        timeConstant: Double,
    ): Double = value * kotlin.math.exp(-days / timeConstant)
}

data class FitnessStartValues(
    val date: kotlinx.datetime.LocalDate,
    val fitness: Double,
    val fatigue: Double,
    val source: FitnessStartSource,
)

enum class FitnessStartSource {
    PROJECTED,
    PROJECTED_RUNS,
    PROJECTED_RUNS_NO_HISTORY,
    PROJECTED_RUNS_UNAVAILABLE,
    TODAY,
    DECAYED,
    NO_HISTORY,
    UNAVAILABLE,
}
