package com.runningcoach.domain

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import kotlin.math.ceil

/** What the user asked for; [startDate] null means the default start, [volumeCeiling] is in the method's unit. */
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

/** A validated request: [startDate] is a Monday, [weeks] includes race week, [anchorVdot] sets every band. */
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
)

object PlanRequestValidator {
    const val FIELD_RUNS_PER_WEEK = "runsPerWeek"
    const val FIELD_RACE_DATE = "raceDate"
    const val FIELD_START_DATE = "startDate"
    const val FIELD_LONG_RUN_DAY = "longRunDay"
    const val FIELD_VOLUME_CEILING = "volumeCeiling"

    const val NO_ANCHOR_MESSAGE =
        "Mark an activity as a hard effort or enter a recent race result, so the plan has a fitness anchor."
    const val NO_CEILING_MESSAGE = "Enter a weekly volume ceiling, so the plan knows how much volume it may build to."

    // SPEC "Generator input limits and constraints".
    private val RUNS_PER_WEEK = 3..7
    private val PLAN_WEEKS = 6..30
    private const val TENTHS = 10.0

    /** The first Monday strictly after [today], so a Monday's default is the next week. */
    fun defaultStartDate(today: LocalDate): LocalDate = today.with(TemporalAdjusters.next(DayOfWeek.MONDAY))

    /** Weeks from the Monday [start] through the race week, inclusive. */
    fun planWeeks(
        start: LocalDate,
        raceDate: LocalDate,
    ): Int = ChronoUnit.WEEKS.between(start, raceDate.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))).toInt() + 1

    /** A missing anchor or ceiling blocks; otherwise every invalid input is reported at once. */
    fun validate(req: PlanRequest): PlanValidation {
        val anchor = req.anchor ?: return PlanValidation.Blocked(NO_ANCHOR_MESSAGE)
        val ceiling = req.volumeCeiling?.takeIf { it > 0.0 } ?: return PlanValidation.Blocked(NO_CEILING_MESSAGE)
        val start = req.startDate ?: defaultStartDate(req.today)
        val availableDays = DayOfWeek.entries.size - req.unavailableDays.size
        val startIsMonday = start.dayOfWeek == DayOfWeek.MONDAY
        val weeks = planWeeks(start, req.raceDate)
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
                if (!startIsMonday) {
                    add(ValidationError(FIELD_START_DATE, "The start date $start is not a Monday."))
                } else if (start.isBefore(req.today)) {
                    add(ValidationError(FIELD_START_DATE, "The start date $start is before today (${req.today})."))
                }
                // A week count from a non-Monday start would be a second, misleading error.
                if (startIsMonday && weeks !in PLAN_WEEKS) {
                    add(
                        ValidationError(
                            FIELD_RACE_DATE,
                            "The race date ${req.raceDate} makes a $weeks-week plan; plans run ${PLAN_WEEKS.first} to " +
                                "${PLAN_WEEKS.last} weeks.",
                        ),
                    )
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
        val spec =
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
                anchorVdot = AnchorSelector.anchorVdot(anchor),
            )
        // Below this the easy runs drop under the method minimum or race week cannot taper (a marathon on a low ceiling).
        val minimum = PlanGenerator.minimumCeiling(spec)
        if (ceiling < minimum) {
            val needed = volumeText(minimum, req.method.volumeUnit)
            return PlanValidation.Invalid(
                listOf(
                    ValidationError(
                        FIELD_VOLUME_CEILING,
                        "The weekly volume ceiling must be at least $needed for ${req.runsPerWeek} runs a week and this race.",
                    ),
                ),
            )
        }
        return PlanValidation.Ok(spec)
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
