package com.runningcoach.ui

import com.runningcoach.domain.PlanGenerator
import com.runningcoach.domain.PlanGoalInput
import com.runningcoach.domain.PlanRequest
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.RecoveryRace
import com.runningcoach.domain.methodFor
import com.runningcoach.domain.parseGoalTime
import kotlinx.datetime.LocalDate

/** The plan request a plan-builder form describes, read before validation. */
internal object GeneratorRequest {
    /** The weeks field's error for text that is no whole number. */
    const val WEEKS_NUMBER_MESSAGE = "Enter the weeks as a whole number."

    /**
     * The request [form] describes as of the [loaded] inputs' day, and the field errors of what the validator cannot
     * report: text that does not parse, a missing race date or race day, a Base plan's weeks out of range. The request is
     * null while the goal ([goal]) is incomplete or before a load. The plan name is not read, as it does not shape the
     * plan, nor are the fields [form]'s plan type does not show. A blank ceiling leaves the request's ceiling null, so
     * the default is computed for the inputs as they stand; a blank current volume also reports a blank ceiling, as no
     * default can be computed without it (AC 66). A Post-race plan has no ceiling field and builds from V_race. The
     * request carries the availability of the plan's dates (SPEC AC 24).
     */
    fun read(
        form: GeneratorState,
        loaded: LoadedInputs,
    ): Pair<PlanRequest?, Map<String, String>> {
        val errors = mutableMapOf<String, String>()
        val method = methodFor(form.method)
        val goal = goal(form, errors) { GeneratorDefaults.vRace(it.raceDate, method.volumeUnit, loaded) }
        val hasCeiling = form.planType != PlanType.POST_RACE

        fun number(
            input: VolumeInput,
            field: String,
            name: String,
        ): Double? =
            input.number.also {
                if (it == null && input.text.isNotBlank()) errors[field] = "Enter the $name as a positive number."
            }
        val ceiling = if (hasCeiling) number(form.ceiling, PlanRequestValidator.FIELD_VOLUME_CEILING, "weekly volume ceiling") else null
        number(form.currentVolume, GeneratorFields.CURRENT_VOLUME, "current weekly volume")
        val recentLongestRun = number(form.recentLongestRun, GeneratorFields.RECENT_LONGEST_RUN, "longest recent run")
        if (recentLongestRun != null && recentLongestRun > PlanGenerator.LARGEST_CEILING) {
            errors[GeneratorFields.RECENT_LONGEST_RUN] = "The longest recent run is too large to plan for."
        }
        val currentVolume = form.currentVolumeValue
        val startingVolume = (goal as? PlanGoalInput.PostRace)?.vRace ?: currentVolume
        if (
            form.recentLongestRun.text.isNotBlank() &&
            recentLongestRun != null &&
            startingVolume != null &&
            recentLongestRun > startingVolume
        ) {
            errors[GeneratorFields.RECENT_LONGEST_RUN] = "The longest recent run can't exceed your starting weekly volume."
        }
        if (hasCeiling && form.currentVolume.text.isBlank() && currentVolume == null) {
            errors[GeneratorFields.CURRENT_VOLUME] = PlanRequestValidator.NO_CURRENT_VOLUME_MESSAGE
            if (form.ceiling.text.isBlank()) errors[PlanRequestValidator.FIELD_VOLUME_CEILING] = PlanRequestValidator.NO_CEILING_MESSAGE
        }
        val day = loaded.today
        if (goal == null || day == null) return null to errors
        val basis = form.projectedFigures?.basis ?: loaded.bases[method.volumeUnit] ?: ProgressionBasis()
        val start = form.startDate ?: PlanRequestValidator.defaultStartDate(day)
        val request =
            PlanRequest(
                name = form.name.trim(),
                method = method,
                anchor = form.selectedAnchor,
                goal = goal,
                startDate = form.startDate,
                runsPerWeek = form.runsPerWeek,
                unavailableDays = form.unavailableDays,
                longRunDay = form.longRunDay,
                volumeCeiling = ceiling,
                today = day,
                basis =
                    basis.copy(
                        currentVolume = currentVolume,
                        recentLongestRun = form.recentLongestRunValue,
                        currentVolumeEdited = form.currentVolume.text.isNotBlank(),
                    ),
                goalTimeSec = if (goal is PlanGoalInput.Race) parseGoalTime(form.goalTime) else null,
                downWeekEvery = form.downWeekEvery.takeIf { goal.type.hasDownWeeks },
                limitedWeekdays = form.limitedWeekdays,
                availability = GeneratorDefaults.availability(goal, start, loaded),
                distanceUnit = form.distanceUnit,
                anchorProjected = form.anchorProjected,
            )
        return request to errors
    }

    /**
     * The goal [form]'s plan type stands for, from that type's fields only, so switching types keeps the others (SPEC
     * AC 109), with the errors in [errors] that keep it from being one: a Race plan's missing race date (and a goal time
     * that does not parse, which does not), a Base plan's weeks that are no whole number in range, a Post-race plan's
     * missing race day. A Post-race goal's V_race is [vRace] of its race.
     */
    fun goal(
        form: GeneratorState,
        errors: MutableMap<String, String>,
        vRace: (RecoveryRace) -> Double?,
    ): PlanGoalInput? =
        when (form.planType) {
            PlanType.RACE -> {
                goalTimeError(form.goalTime)?.let { errors[GeneratorFields.GOAL_TIME] = it }
                if (form.raceDate == null) errors[PlanRequestValidator.FIELD_RACE_DATE] = PlanRequestValidator.RACE_DATE_MISSING
                form.raceDate?.let { PlanGoalInput.Race(it, form.raceDistanceM) }
            }
            PlanType.BASE -> {
                val text = form.baseWeeks.trim()
                // Checked here, before any date is walked: a typed 2000000000 would otherwise stall the form. A whole number
                // past Int is read as the largest, so it gets the range error too.
                val weeks =
                    if (text.isEmpty()) {
                        PlanRequestValidator.DEFAULT_BASE_WEEKS
                    } else {
                        text.toIntOrNull() ?: Int.MAX_VALUE.takeIf { isWholeNumber(text) }
                    }
                when {
                    weeks == null -> errors[PlanRequestValidator.FIELD_WEEKS] = WEEKS_NUMBER_MESSAGE
                    weeks !in PlanRequestValidator.BASE_WEEKS ->
                        errors[PlanRequestValidator.FIELD_WEEKS] =
                            PlanRequestValidator.BASE_WEEKS_MESSAGE
                }
                weeks?.takeIf { it in PlanRequestValidator.BASE_WEEKS }?.let(PlanGoalInput::Base)
            }
            PlanType.MAINTENANCE -> PlanGoalInput.Maintenance
            PlanType.POST_RACE -> {
                if (form.postRaceDate == null) errors[PlanRequestValidator.FIELD_RACE_DAY] = PlanRequestValidator.RACE_DAY_MISSING
                form.postRaceDate?.let { date ->
                    RecoveryRace(date, form.postRaceDistanceM).let { PlanGoalInput.PostRace(it, vRace(it)) }
                }
            }
        }

    /**
     * The last day of the plan [form] describes when it starts as set, or on the default start after [day]; null while
     * its goal is incomplete or longer than any plan ([GeneratorDefaults.planLastDay]).
     */
    fun lastDay(
        form: GeneratorState,
        day: LocalDate,
    ): LocalDate? {
        val goal = goal(form, mutableMapOf()) { null }?.goal() ?: return null
        return GeneratorDefaults.planLastDay(goal, form.startDate ?: PlanRequestValidator.defaultStartDate(day))
    }
}

/** Whether [text] is a whole number of any size, optionally negative, as `toBigIntegerOrNull` reads one. */
private fun isWholeNumber(text: String): Boolean {
    val digits = if (text.length > 1 && text[0] == '-') text.substring(1) else text
    return digits.isNotEmpty() && digits.all { it.digitToIntOrNull() != null }
}
