package com.runningcoach.ui

import androidx.compose.runtime.getValue
import com.runningcoach.app.CreateResult
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.Availability
import com.runningcoach.domain.BaseReadinessNote
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.FitnessProjectionDay
import com.runningcoach.domain.FitnessStartSource
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.MAX_GOAL_TIME_SEC
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanReadinessState
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.PlannedWorkout
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.ReadinessNote
import com.runningcoach.domain.ReadinessSignals
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.RunPattern
import com.runningcoach.domain.SafeBuildWarning
import com.runningcoach.domain.TrainingLoadCalibration
import com.runningcoach.domain.WorkoutLoadEstimate
import com.runningcoach.domain.countOf
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.parseGoalTime
import com.runningcoach.domain.parseRaceTime
import com.runningcoach.domain.planWeeks
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate

/** A volume as the user typed it, in a display unit of [perUnit] metres or seconds. */
data class TypedVolume(
    val text: String,
    val perUnit: Double,
)

/**
 * A volume field as the user left it: [text] in the method's unit (metres for Daniels, seconds for Singles), blank for
 * the app's value, and [typed] the same value as the user typed it in a display unit.
 */
data class VolumeInput(
    val text: String = "",
    val typed: TypedVolume? = null,
) {
    /** [text] as a positive finite number, or null. */
    val number: Double? get() = positiveOrNull(text)

    /** The value in a display unit of [perUnit] metres or seconds: as typed in that unit, else converted ([entryText]). */
    fun display(perUnit: Double): String =
        typed?.takeIf { it.perUnit == perUnit }?.text
            ?: text.trim().toDoubleOrNull()?.let { entryText(it, perUnit) }
            ?: text

    companion object {
        /** [text] typed in a display unit of [perUnit] metres or seconds; text that is no number is kept as is. */
        fun typed(
            text: String,
            perUnit: Double,
        ): VolumeInput = VolumeInput(text.trim().toDoubleOrNull()?.let { formatDecimal(it * perUnit) } ?: text, TypedVolume(text, perUnit))
    }
}

/** [value] (metres or seconds) as a volume field takes it in a display unit of [perUnit]: a number, one decimal at most. */
fun entryText(
    value: Double,
    perUnit: Double,
): String = formatOneDecimal(value / perUnit).removeSuffix(".0")

/** Why [text] is no goal time (`parseGoalTime`), or null when it is one or is blank, which means no goal (SPEC AC 83). */
internal fun goalTimeError(text: String): String? =
    when {
        text.isBlank() -> null
        parseRaceTime(text) == null -> "Enter the goal time as h:mm:ss or m:ss."
        parseGoalTime(text) == null -> "Enter a goal time of at most ${formatDuration(MAX_GOAL_TIME_SEC.toLong())}."
        else -> null
    }

/**
 * The generator form for the selected athlete. [raceDate] is null until chosen, and so is [startDate] until a load
 * fills in the default; [goalTime] is an optional `h:mm:ss` or `m:ss` race goal. A blank [ceiling] stands for
 * [defaultCeiling], the default for the inputs as they stand once computed (null while they change); a blank
 * [currentVolume] stands for [computedCurrentVolume], and [recentLongestRun] for [computedRecentLongestRun]; future
 * starts compute both from the projected calendar history. Neither default is ever written into its field.
 * [warning] is the preview's
 * safe-build notice and [checks] its Checks card; [selectedWeek] is the week the preview peeks at.
 * [thresholdHrFloor] is the floor in bpm of the athlete's running threshold heart-rate zone, null without one.
 * [calendarNote] says when calendar events could not be read. [recentRuns] are the lookback's runs, newest first, as
 * of [today], the last load's date (null until a load completes). [limitedWeekdays] are the LIMITED weekdays with their
 * caps in seconds (null: none) (AC 60), and [readinessNote] is a Race plan's non-blocking readiness note (AC 159–161),
 * [readinessBaseNote] its base advice before a race date is set, and [planReadiness] how the preview's plan fits the
 * race's needs: Pending only while a preview for the inputs on screen is coming, null while none is (an invalid form).
 * [prefilled] are the fields a load or edit prefilled ([GeneratorDefaults]) that the user has not set since: the run
 * pattern from intervals.icu weekday availability or recent runs (SPEC AC 54, 57), the calendar's race fields
 * (AC 152), a preselected Post-race recovery (AC 129), the predicted goal (AC 167–175, 217) and the plan name;
 * [autoNamed] says the name is the default [GeneratorDefaults.withDefaultName] filled in, which follows the form.
 *
 * [planType] picks the plan's fields (SPEC AC 104–109): a Base plan's [baseWeeks] (blank for the default), a Race or
 * Base plan's [downWeekEvery] (null: Off), and a Post-race plan's race run [postRaceDistanceM] and race day
 * [postRaceDate]; switching keeps every other type's fields. [raceDayNote] says that an away span covers race day
 * (AC 26, 27, 211), and [handOff] offers the plan after a recovery that is ending (AC 130).
 *
 * [fieldErrors] holds every field's error as the form stands; the form shows only [shownErrors], as [formErrors] says:
 * those of the fields the user has left or a load prefilled, and all of them once they have pressed Create (DESIGN
 * "Forms").
 *
 * [replaced] is the applied plan the shown [result] was written in the place of, as the confirmed replace prompt named
 * it (null: it replaced none), for the receipt. [renamedTo] is the default plan name numbered anew after the shown
 * [result] failed with its name left taken in the library (null: not renamed), so Create can write again (QA-8).
 *
 * [goalNote] says briefly why an untouched goal is left blank (QA-14), null otherwise.
 *
 * [raceSuggestedFor] is the method an untouched race distance's readiness suggestion was made for (null: none made yet),
 * so a method switch, and a reload after it, keeps the race the runner is aiming at (QA-2).
 */
data class GeneratorState(
    val loading: Boolean = false,
    val error: String? = null,
    val method: MethodId = MethodId.DANIELS,
    val name: String = "",
    val raceDate: LocalDate? = null,
    val raceDistanceM: Double = FIVE_K_M,
    val startDate: LocalDate? = null,
    val runsPerWeek: Int = 5,
    val goalTime: String = "",
    val goalNote: String? = null,
    val unavailableDays: Set<DayOfWeek> = emptySet(),
    val longRunDay: DayOfWeek = DayOfWeek.SUNDAY,
    val limitedWeekdays: Map<DayOfWeek, Int?> = emptyMap(),
    val ceiling: VolumeInput = VolumeInput(),
    val currentVolume: VolumeInput = VolumeInput(),
    val recentLongestRun: VolumeInput = VolumeInput(),
    val computedCurrentVolume: Double? = null,
    val computedRecentLongestRun: Double? = null,
    val defaultCeiling: Double? = null,
    val hardEffortIds: Set<String> = emptySet(),
    val thresholdHrFloor: Double? = null,
    val candidates: List<AnchorCandidate> = emptyList(),
    val recentRuns: List<RunActivity> = emptyList(),
    val today: LocalDate? = null,
    val selectedAnchor: AnchorCandidate? = null,
    val baseAnchor: AnchorCandidate? = null,
    val anchorEdited: Boolean = false,
    val anchorProjected: Boolean = false,
    val projectedFigures: ProjectedStartingFigures? = null,
    val validation: PlanValidation? = null,
    val fieldErrors: Map<String, String> = emptyMap(),
    val preview: GeneratedPlan? = null,
    val warning: SafeBuildWarning? = null,
    val checks: List<CheckRow> = emptyList(),
    val selectedWeek: Int = 0,
    val calendarNote: String? = null,
    val replacePrompt: ReplaceInfo? = null,
    val result: CreateResult? = null,
    val replaced: ReplaceInfo? = null,
    val renamedTo: String? = null,
    val writing: Boolean = false,
    val planType: PlanType = PlanType.RACE,
    val baseWeeks: String = "",
    val downWeekEvery: Int? = null,
    val postRaceDistanceM: Double = FIVE_K_M,
    val postRaceDate: LocalDate? = null,
    val raceDayNote: String? = null,
    val handOff: HandOffNotice? = null,
    val readinessNote: ReadinessNote? = null,
    val readinessBaseNote: BaseReadinessNote? = null,
    val planReadiness: PlanReadinessState? = null,
    val prefilled: Set<Prefill> = emptySet(),
    val autoNamed: Boolean = false,
    val formErrors: FormErrors = FormErrors(),
    val raceSuggestedFor: MethodId? = null,
    /** The unit the plan is written in: the display unit (QA-6). */
    val distanceUnit: DistanceUnit = DistanceUnit.MI,
    /** Editable CTL/ATL anchor values for the estimate-only fitness projection. */
    val startingFitness: String = "",
    val startingFatigue: String = "",
    val startingFitnessSource: FitnessStartSource? = null,
    val startingFatigueSource: FitnessStartSource? = null,
    val startingFitnessDate: LocalDate? = null,
    /** Estimates belong to the same input version as [preview]. */
    val workoutLoads: Map<PlannedWorkout, WorkoutLoadEstimate> = emptyMap(),
    val fitnessProjection: List<FitnessProjectionDay> = emptyList(),
    val loadCalibration: TrainingLoadCalibration? = null,
) {
    /**
     * The errors the form shows (DESIGN "Forms"): of the fields the user has left, of the prefilled ones they have not
     * set since, and all of them once they have pressed Create.
     */
    val shownErrors: Map<String, String> get() = formErrors.shown(fieldErrors, prefilled.flatMap { it.fields }.toSet())

    /** The current volume the plan builds from: the typed one, or the computed one while the field is blank. */
    val currentVolumeValue: Double? get() = if (currentVolume.text.isBlank()) computedCurrentVolume else currentVolume.number

    /** The recent longest run the plan builds from: the typed one, or the computed one while the field is blank. */
    val recentLongestRunValue: Double?
        get() = if (recentLongestRun.text.isBlank()) computedRecentLongestRun else recentLongestRun.number

    /**
     * Whether "Create only" and "Create and apply" are enabled: a preview to write, a plan name to write it under, no
     * write running and no load reading the inputs again. The name only labels the plan, so a blank one blocks these
     * and not the preview.
     */
    val canWrite: Boolean get() = preview != null && name.isNotBlank() && !writing && !loading

    /**
     * Whether Create only and Create and apply take a press: whenever they write ([canWrite]), and whenever a field has an
     * error, when a press writes nothing and shows every error instead; never while a write or a load runs.
     */
    val createPressable: Boolean get() = !writing && !loading && (canWrite || fieldErrors.isNotEmpty())

    /**
     * The hard-efforts list collapsed (SPEC AC 113): the runs that are likely races or workouts
     * ([AnchorSelector.likelyEffort] against the selected anchor and [thresholdHrFloor]), whatever their date. Worked out
     * once for this state.
     */
    val hardEffortRows: HardEffortRows by lazy {
        val shown = recentRuns.filter { AnchorSelector.likelyEffort(it, hardEffortIds, selectedAnchor, thresholdHrFloor) }
        HardEffortRows(shown, recentRuns.size - shown.size)
    }

    /** The athlete's typical recent easy pace in sec/mi ([AnchorSelector.typicalEasyPace]), null without one (QA-1). */
    val typicalEasyPace: Double? by lazy {
        today?.let { AnchorSelector.typicalEasyPace(recentRuns, hardEffortIds, it, thresholdHrFloor) }
    }

    /** Whether the selected anchor is estimated from the athlete's easy runs, with no race or hard effort (QA-1). */
    val anchorEstimated: Boolean get() = selectedAnchor?.source == AnchorSource.EASY_RUNS

    /** A non-negative finite Fitness anchor, or null while it is blank or invalid. */
    val startingFitnessValue: Double? get() = nonNegativeFinite(startingFitness)

    /** A non-negative finite Fatigue anchor, or null while it is blank or invalid. */
    val startingFatigueValue: Double? get() = nonNegativeFinite(startingFatigue)
}

internal fun GeneratorState.folderStartingValue(field: Prefill): Double? {
    val value: Double?
    val source: FitnessStartSource?
    when (field) {
        Prefill.STARTING_FITNESS -> {
            value = startingFitnessValue
            source = startingFitnessSource
        }
        Prefill.STARTING_FATIGUE -> {
            value = startingFatigueValue
            source = startingFatigueSource
        }
        else -> return null
    }
    val unavailable = source == FitnessStartSource.UNAVAILABLE || source == FitnessStartSource.PROJECTED_RUNS_UNAVAILABLE
    return value.takeUnless { field in prefilled && unavailable }
}

/**
 * The plan after a Post-race plan's recovery, whose [lastRecoveryDay] is near (SPEC AC 130): it starts on [startDate],
 * with that plan's [method], and Base building builds to its [vRace], in that method's unit (null: none recorded).
 */
data class HandOffNotice(
    val lastRecoveryDay: LocalDate,
    val startDate: LocalDate,
    val vRace: Double?,
    val method: MethodId,
)

/** The hard-efforts list's rows when collapsed, [shown], and how many runs that leaves out, [hidden]. */
data class HardEffortRows(
    val shown: List<RunActivity>,
    val hidden: Int,
)

/** Projected starting figures and, when usable, daily loads for a future-start plan's Fitness/Fatigue estimate. */
data class ProjectedStartingFigures(
    val startDate: LocalDate,
    val coverageThrough: LocalDate?,
    val plannedRuns: Int,
    val qualityWeeks: Int,
    val coverageWeeks: Int,
    val usesProjection: Boolean,
    val basis: ProgressionBasis,
    val pattern: RunPattern?,
    val readiness: ReadinessSignals?,
    val projectedAnchor: AnchorCandidate?,
    val fitnessLoads: Map<LocalDate, Double>? = null,
)

/** How [day]'s toggle reads when it is a limited weekday, "Limited" or "Limited ≤ 45 min"; null when it is not (SPEC AC 60). */
fun GeneratorState.limitedLabel(day: DayOfWeek): String? {
    if (day !in limitedWeekdays) return null
    return Availability.LIMITED.label(limitedWeekdays[day])
}

/** The ceiling to show in a display unit of [perUnit] metres or seconds ([VolumeInput.display]). */
fun GeneratorState.ceilingText(perUnit: Double): String = ceiling.display(perUnit)

/**
 * The blank ceiling field's hint, the default it stands for as the field takes it in a display unit of [perUnit] metres
 * or seconds, its unit left to the field's suffix (`20`); null while the default is unknown.
 */
fun GeneratorState.ceilingHint(perUnit: Double): String? = defaultCeiling?.let { entryText(it, perUnit) }

/** The current volume to show in a display unit of [perUnit] metres or seconds ([VolumeInput.display]); blank for the computed one. */
fun GeneratorState.currentVolumeText(perUnit: Double): String = currentVolume.display(perUnit)

/**
 * The blank current-volume field's hint, the computed volume it stands for as [ceilingHint] shows a volume; null without
 * one, or once a volume is typed.
 */
fun GeneratorState.currentVolumeHint(perUnit: Double): String? =
    computedCurrentVolume?.takeIf { currentVolume.text.isBlank() }?.let { entryText(it, perUnit) }

/** The blank longest-run field's hint, the computed starting run in a display unit, null without one or when typed. */
fun GeneratorState.recentLongestRunHint(perUnit: Double): String? =
    computedRecentLongestRun?.takeIf { recentLongestRun.text.isBlank() }?.let { entryText(it, perUnit) }

/**
 * The start date's help: the full weeks to race day, `11 weeks`, plus the days of a partial first week before them,
 * `11 weeks + 3 days`, when the start is not a Monday (SPEC AC 128); null until both dates are set, race after start. A
 * race in the start's own week has no full week to count, so the help gives the plan lengths the validator takes.
 */
fun GeneratorState.weeksHelp(): String? {
    val start = startDate ?: return null
    val race = raceDate?.takeIf { it > start } ?: return null
    val weeks = PlanRequestValidator.planWeeks(start, race)
    if (weeks == 1) {
        val range = PlanRequestValidator.PLAN_WEEKS
        return "The race is in the start's week; plans run ${range.first} to ${range.last} weeks."
    }
    if (start.dayOfWeek == DayOfWeek.MONDAY) return countOf(weeks, "week")
    // The partial week runs from the start to the next Monday, where full week 1 begins.
    val leadInDays = start.daysTo(mondayOnOrBefore(start).plusWeeks(1))
    return "${countOf(weeks - 1, "week")} + ${countOf(leadInDays, "day")}"
}

/** [text] as a positive finite number, or null. */
private fun positiveOrNull(text: String): Double? = text.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }

private fun nonNegativeFinite(text: String): Double? = text.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }

/** The form's own [GeneratorState.fieldErrors] keys, beside the request validator's. */
object GeneratorFields {
    /** The plan (folder) name, which the request validator does not check. */
    const val NAME = "name"

    /** The current weekly volume, which the form reads before validation. */
    const val CURRENT_VOLUME = "currentVolume"

    /** The longest recent run used for the plan's per-run progression guard. */
    const val RECENT_LONGEST_RUN = "recentLongestRun"

    /** The optional goal time, which only the plan record keeps. */
    const val GOAL_TIME = "goalTime"
}
