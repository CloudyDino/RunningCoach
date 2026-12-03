package com.runningcoach.domain

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor

/**
 * What the user asked for; [startDate] null means the default start, [volumeCeiling] is in the method's unit.
 * [currentVolume], [establishedVolume] and [recentLongestRun] are in the method's unit too (SPEC AC 40, 43, 56);
 * [currentVolumeEdited] marks a current volume the user typed rather than the computed one; [recentInjury]
 * (`Analytics.recentInjury`) rules out regaining [establishedVolume] (AC 150).
 */
data class PlanRequest(
    val name: String,
    val method: TrainingMethod,
    val anchor: AnchorCandidate?,
    val raceDate: LocalDate,
    val raceDistanceM: Double,
    val startDate: LocalDate?,
    val runsPerWeek: Int,
    val unavailableDays: Set<DayOfWeek>,
    val longRunDay: DayOfWeek,
    val volumeCeiling: Double?,
    val today: LocalDate,
    val currentVolume: Double? = null,
    val currentVolumeEdited: Boolean = false,
    val establishedVolume: Double? = null,
    val recentLongestRun: Double? = null,
    val recentInjury: Boolean = false,
)

/** A rejected input; [field] is one of the `FIELD_` names on [PlanRequestValidator]. */
data class ValidationError(
    val field: String,
    val message: String,
)

sealed interface PlanValidation {
    data class Ok(
        val spec: PlanSpec,
    ) : PlanValidation

    data class Invalid(
        val errors: List<ValidationError>,
    ) : PlanValidation

    /** Generation cannot start until the user supplies what [message] asks for. */
    data class Blocked(
        val message: String,
    ) : PlanValidation
}

/**
 * A validated request: [startDate] is the athlete's first day, [weeks] counts from [folderStart] through race week,
 * [anchorVdot] sets every band. The volume inputs are [PlanRequest]'s.
 */
data class PlanSpec(
    val name: String,
    val method: TrainingMethod,
    val startDate: LocalDate,
    val raceDate: LocalDate,
    val raceDistanceM: Double,
    val weeks: Int,
    val runsPerWeek: Int,
    val unavailableDays: Set<DayOfWeek>,
    val longRunDay: DayOfWeek,
    val volumeCeiling: Double,
    val anchorVdot: Double,
    val currentVolume: Double,
    val currentVolumeEdited: Boolean = false,
    val establishedVolume: Double? = null,
    val recentLongestRun: Double? = null,
    val recentInjury: Boolean = false,
) {
    /** The Monday on or before [startDate]: intervals.icu dates every plan workout from it (SPEC AC 129). */
    val folderStart: LocalDate get() = mondayOnOrBefore(startDate)

    /** 1 when [startDate] is not a Monday, so week 0 is a partial lead-in before full week 1, else 0 (SPEC AC 144). */
    val leadInWeeks: Int get() = if (startDate == folderStart) 0 else 1

    /** Full weeks F, race week included. */
    val fullWeeks: Int get() = weeks - leadInWeeks

    /** Build weeks B = F − 3, ending at the peak week before the taper weeks and race week (SPEC AC 53, 144). */
    val buildWeeks: Int get() = (fullWeeks - 1 - TAPER_SHARES.size).coerceAtLeast(0)

    /** The week index, in weeks from [folderStart], of full week [fullWeek] (week 1 is the first). */
    fun weekIndex(fullWeek: Int): Int = leadInWeeks + fullWeek - 1

    /** The full-week number of the week [index] weeks from [folderStart]; null for the partial lead-in week. */
    fun fullWeekOf(index: Int): Int? = (index + 1 - leadInWeeks).takeIf { it >= 1 }

    /** The week index of the peak, full week B. */
    val peakWeekIndex: Int get() = weekIndex(buildWeeks)

    /** The athlete volumes the plan's progression is built from; its record stores them for rule 1 (SPEC AC 147). */
    val basis: ProgressionBasis
        get() = ProgressionBasis(currentVolume, establishedVolume, recentInjury, recentLongestRun, currentVolumeEdited)
}

object PlanRequestValidator {
    const val FIELD_RUNS_PER_WEEK = "runsPerWeek"
    const val FIELD_RACE_DATE = "raceDate"
    const val FIELD_START_DATE = "startDate"
    const val FIELD_LONG_RUN_DAY = "longRunDay"
    const val FIELD_RACE_DISTANCE = "raceDistanceM"
    const val FIELD_VOLUME_CEILING = "volumeCeiling"
    const val FIELD_ANCHOR = "anchor"

    const val NO_ANCHOR_MESSAGE =
        "Mark an activity as a hard effort or enter a recent race result, so the plan has a fitness anchor."
    const val NO_CEILING_MESSAGE = "Enter a weekly volume ceiling, so the plan knows how much volume it may build to."
    const val NO_CURRENT_VOLUME_MESSAGE = "Enter your current weekly volume, so the plan has a starting volume."
    const val NO_FITTING_CEILING_MESSAGE = "No weekly volume ceiling fits this plan."

    // SPEC "Generator input limits and constraints".
    private val RUNS_PER_WEEK = 3..7
    private val PLAN_WEEKS = 6..30

    // The standard race distances anchors normalise to (SPEC AC 45), a mile through a marathon.
    private val RACE_DISTANCE_M = METERS_PER_MILE..MARATHON_M
    private const val TENTHS = 10.0

    /** The first Monday strictly after [today], so a Monday's default is the next week. */
    fun defaultStartDate(today: LocalDate): LocalDate = today.with(TemporalAdjusters.next(DayOfWeek.MONDAY))

    /** Weeks from the Monday on or before [start] through the race week, inclusive. */
    fun planWeeks(
        start: LocalDate,
        raceDate: LocalDate,
    ): Int = ChronoUnit.WEEKS.between(mondayOnOrBefore(start), mondayOnOrBefore(raceDate)).toInt() + 1

    /**
     * A missing anchor or current volume blocks; then every invalid field is reported at once; then a missing ceiling
     * blocks, and so does a plan no ceiling fits. Whether the ceiling fits the plan is checked only once every other
     * field is valid, because the plan must be built to know.
     */
    fun validate(req: PlanRequest): PlanValidation {
        val ceiling = req.volumeCeiling?.takeIf { it > 0.0 }
        val spec =
            when (val checked = check(req, ceiling ?: PlanGenerator.LARGEST_CEILING)) {
                is PlanValidation.Ok -> checked.spec
                else -> return checked
            }
        if (ceiling == null) return PlanValidation.Blocked(NO_CEILING_MESSAGE)
        if (PlanGenerator.fitsAt(spec, ceiling)) return PlanValidation.Ok(spec)
        // Too low a ceiling leaves runs under the method minimum or no room to taper (a marathon on a low ceiling).
        val minimum = minimumCeiling(spec) ?: return PlanValidation.Blocked(NO_FITTING_CEILING_MESSAGE)
        val unit = req.method.volumeUnit
        val forPlan = "for ${req.runsPerWeek} runs a week and this race"
        val message =
            if (minimum > ceiling) {
                "The weekly volume ceiling must be at least ${volumeText(minimum, unit)} $forPlan."
            } else {
                // Fitting is not monotone in the ceiling (AC 12), so a ceiling above the minimum may still not fit.
                val nearest = nearestFittingCeilings(spec, ceiling, minimum).map { volumeText(it, unit) }
                val fitting = if (nearest.size == 1) "ceiling that fits is" else "ceilings that fit are"
                "This plan does not fit a weekly volume ceiling of ${volumeText(ceiling, unit)} $forPlan; the nearest " +
                    "$fitting ${nearest.joinToString(" and ")}."
            }
        return PlanValidation.Invalid(listOf(ValidationError(FIELD_VOLUME_CEILING, message)))
    }

    /**
     * The ceiling a blank ceiling field stands for: the safe-ramp peak of [req]'s plan (SPEC AC 59). Null while [req]
     * lacks an anchor or a current volume or has an invalid field, so its plan cannot be built.
     */
    fun defaultCeiling(req: PlanRequest): Double? =
        (check(req, PlanGenerator.LARGEST_CEILING) as? PlanValidation.Ok)?.spec?.let(PlanGenerator::safeRampPeak)

    /**
     * The non-blocking notice for a [plan] whose ceiling is above what the progression rule reaches in its build weeks
     * (SPEC AC 60), naming a recent injury as the reason regain is off (AC 150) and, when the per-run guard shortened
     * a week-1 run, that run and the athlete's longest recent run (AC 61). Null for a ceiling at or below the safe-ramp
     * peak, or within [ProgressionRule.roundingTolerance] of it (AC 62).
     */
    fun safeBuildWarning(plan: GeneratedPlan): String? {
        val spec = plan.spec
        val peak = PlanGenerator.safeRampPeak(spec)
        val method = spec.method
        if (spec.volumeCeiling <= peak + ProgressionRule.roundingTolerance(method.volumeUnit)) return null
        val injury = if (spec.recentInjury) " A recent injury rules out a faster regain of your past volume." else ""
        val perRun =
            plan.longestWeek1Run
                ?.let { longest ->
                    val recent = spec.recentLongestRun?.let { "your longest recent run is ${formatVolume(method, it)}" }
                    " Your longest week-1 run is ${formatVolume(method, longest)}; ${recent ?: "you have no recent run"}."
                }.orEmpty()
        return "Reaching ${formatVolume(method, spec.volumeCeiling)} from ${formatVolume(method, spec.currentVolume)} in " +
            "${spec.buildWeeks} weeks exceeds the safe build rate; the plan will peak at ${formatVolume(method, peak)}." +
            injury + perRun
    }

    /**
     * [req] as a spec at [ceiling], or why it has none: a missing anchor or current volume, or every invalid field.
     * Whether the plan fits [ceiling] is left to the caller.
     */
    private fun check(
        req: PlanRequest,
        ceiling: Double,
    ): PlanValidation {
        val anchor = req.anchor ?: return PlanValidation.Blocked(NO_ANCHOR_MESSAGE)
        val currentVolume = req.currentVolume ?: return PlanValidation.Blocked(NO_CURRENT_VOLUME_MESSAGE)
        val start = req.startDate ?: defaultStartDate(req.today)
        val availableDays = DayOfWeek.entries.size - req.unavailableDays.size
        val weeks = planWeeks(start, req.raceDate)
        val anchorVdot = AnchorSelector.anchorVdot(anchor)
        val errors =
            buildList {
                if (req.runsPerWeek !in RUNS_PER_WEEK) {
                    add(
                        ValidationError(
                            FIELD_RUNS_PER_WEEK,
                            "Runs per week must be ${RUNS_PER_WEEK.first} to ${RUNS_PER_WEEK.last}, not ${req.runsPerWeek}.",
                        ),
                    )
                } else if (req.runsPerWeek > availableDays) {
                    add(
                        ValidationError(
                            FIELD_RUNS_PER_WEEK,
                            "Runs per week (${req.runsPerWeek}) exceeds the $availableDays weekdays not marked unavailable.",
                        ),
                    )
                }
                if (start.isBefore(req.today)) {
                    add(ValidationError(FIELD_START_DATE, "The start date $start is before today (${req.today})."))
                }
                if (weeks !in PLAN_WEEKS) {
                    add(
                        ValidationError(
                            FIELD_RACE_DATE,
                            "The race date ${req.raceDate} makes a $weeks-week plan; plans run ${PLAN_WEEKS.first} to " +
                                "${PLAN_WEEKS.last} weeks.",
                        ),
                    )
                }
                if (!req.raceDistanceM.isFinite() || req.raceDistanceM !in RACE_DISTANCE_M) {
                    add(
                        ValidationError(
                            FIELD_RACE_DISTANCE,
                            "The race distance must be ${formatDecimal(RACE_DISTANCE_M.start)} m to " +
                                "${formatDecimal(RACE_DISTANCE_M.endInclusive)} m, not ${req.raceDistanceM} m.",
                        ),
                    )
                } else if (Vdot.raceTimeSecOrNull(anchorVdot, req.raceDistanceM) == null) {
                    add(ValidationError(FIELD_RACE_DISTANCE, "The fitness anchor predicts no race time over ${req.raceDistanceM} m."))
                } else if (req.method.bandRaceDistancesM.any { Vdot.raceTimeSecOrNull(anchorVdot, it) == null }) {
                    // Generation would throw on the first band whose race distance the anchor cannot pace.
                    add(
                        ValidationError(
                            FIELD_ANCHOR,
                            "The fitness anchor (VDOT ${formatOneDecimal(anchorVdot)}) is outside the range this method can pace.",
                        ),
                    )
                }
                if (ceiling > PlanGenerator.LARGEST_CEILING) {
                    add(ValidationError(FIELD_VOLUME_CEILING, "The weekly volume ceiling is too large to build a plan for."))
                }
                if (req.longRunDay in req.unavailableDays) {
                    add(
                        ValidationError(
                            FIELD_LONG_RUN_DAY,
                            "The long-run day, ${req.longRunDay.getDisplayName(TextStyle.FULL, Locale.ENGLISH)}, is marked unavailable.",
                        ),
                    )
                }
            }
        if (errors.isNotEmpty()) return PlanValidation.Invalid(errors)
        return PlanValidation.Ok(
            PlanSpec(
                name = req.name,
                method = req.method,
                startDate = start,
                raceDate = req.raceDate,
                raceDistanceM = req.raceDistanceM,
                weeks = weeks,
                runsPerWeek = req.runsPerWeek,
                unavailableDays = req.unavailableDays,
                longRunDay = req.longRunDay,
                volumeCeiling = ceiling,
                anchorVdot = anchorVdot,
                currentVolume = currentVolume,
                currentVolumeEdited = req.currentVolumeEdited,
                establishedVolume = req.establishedVolume,
                recentLongestRun = req.recentLongestRun,
                recentInjury = req.recentInjury,
            ),
        )
    }

    /**
     * The smallest ceiling on the [ProgressionRule.volumeStep] grid, from the generator's [PlanGenerator.ceilingFloor]
     * up to the safe-ramp peak, at which [spec]'s plan fits; the peak itself when no grid value below it fits (SPEC
     * AC 12). Null, without scanning, when the plan does not fit even at the safe-ramp peak (AC 13).
     */
    internal fun minimumCeiling(spec: PlanSpec): Double? {
        val peak = PlanGenerator.safeRampPeak(spec)
        if (!PlanGenerator.fitsAt(spec, peak)) return null
        val step = ProgressionRule.volumeStep(spec.method.volumeUnit)
        // Grid values under the floor cannot fit; starting a step at or below it skips none that can.
        val first = (PlanGenerator.ceilingFloor(spec) / step).toInt().coerceAtLeast(1)
        return generateSequence(first) { it + 1 }
            .map { it * step }
            .takeWhile { it < peak }
            .firstOrNull { PlanGenerator.fitsAt(spec, it) } ?: peak
    }

    /**
     * The ceilings [spec]'s plan fits at nearest [ceiling], one it does not fit at although it is not below the
     * [minimum]: the largest fitting grid value below [ceiling], else [minimum], and the smallest fitting grid value
     * above it, else the safe-ramp peak when that is above it.
     */
    private fun nearestFittingCeilings(
        spec: PlanSpec,
        ceiling: Double,
        minimum: Double,
    ): List<Double> {
        val step = ProgressionRule.volumeStep(spec.method.volumeUnit)
        val peak = PlanGenerator.safeRampPeak(spec)
        val below =
            generateSequence(ceil(ceiling / step).toInt() - 1) { it - 1 }
                .map { it * step }
                .takeWhile { it > minimum }
                .firstOrNull { PlanGenerator.fitsAt(spec, it) } ?: minimum
        val above =
            generateSequence(floor(ceiling / step).toInt() + 1) { it + 1 }
                .map { it * step }
                .takeWhile { it < peak }
                .firstOrNull { PlanGenerator.fitsAt(spec, it) } ?: peak.takeIf { it > ceiling }
        return listOfNotNull(below, above)
    }

    /** [volume] rounded up to the unit the user enters it in, so entering the text clears the check. */
    private fun volumeText(
        volume: Double,
        unit: VolumeUnit,
    ): String =
        when (unit) {
            VolumeUnit.DISTANCE_M -> "${formatOneDecimal(ceil(volume / METERS_PER_MILE * TENTHS) / TENTHS)} mi"
            VolumeUnit.TIME_SEC -> "${ceil(volume / SECONDS_PER_MINUTE).toInt()} min"
        }
}
