package com.runningcoach.ui

import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.formatDisplayDate
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.formatOneDecimal
import kotlinx.datetime.format
import kotlin.math.roundToLong

/**
 * A line of the empty preview's checklist (DESIGN "Plan builder"): [label] with its [value] once set (`Method: Daniels`),
 * or still needed when [value] is null, when [need] finishes "Add … to create the plan."
 */
data class ChecklistItem(
    val label: String,
    val value: String?,
    val need: String,
) {
    val done: Boolean get() = value != null
}

/**
 * What the plan needs before its preview can build, in form order, each done or still needed: the method; a Race
 * plan's race distance and race date, a Base plan's weeks, a Post-race plan's race run and race day; the start; the
 * fitness anchor, "estimated from your easy runs" for an estimate (QA-1); and, for a plan with a ceiling, the starting weekly volume while none is known. [distanceName] names a
 * distance, such as an anchor's, in the display unit.
 */
fun previewChecklist(
    state: GeneratorState,
    distanceName: (Double) -> String,
): List<ChecklistItem> {
    val items = mutableListOf(ChecklistItem("Method", state.method.displayName, "a method"))
    when (state.planType) {
        PlanType.RACE -> {
            items += ChecklistItem("Race distance", inSentence(raceDistanceName(state.raceDistanceM)), "a race distance")
            items += ChecklistItem("Race date", state.raceDate?.let(::formatDisplayDate), "a race date")
        }
        PlanType.BASE -> {
            val weeks = state.baseWeeks.trim().ifEmpty { "${PlanRequestValidator.DEFAULT_BASE_WEEKS}" }
            val valid = PlanRequestValidator.FIELD_WEEKS !in state.fieldErrors
            items += ChecklistItem("Weeks", "$weeks full weeks".takeIf { valid }, "the plan's weeks")
        }
        PlanType.MAINTENANCE -> Unit
        PlanType.POST_RACE -> {
            items += ChecklistItem("Race run", inSentence(raceDistanceName(state.postRaceDistanceM)), "the race run")
            items += ChecklistItem("Race day", state.postRaceDate?.let(::formatDisplayDate), "the race day")
        }
    }
    items += ChecklistItem("Start", state.startDate?.let(::formatDisplayDate), "a start date")
    val anchor =
        state.selectedAnchor?.let {
            // An estimate is no effort of its own: the checklist says what it is (QA-1).
            if (state.anchorEstimated) {
                "estimated from your easy runs"
            } else if (state.anchorProjected) {
                "VDOT ${formatOneDecimal(AnchorSelector.anchorVdot(it))} · projected"
            } else {
                "${distanceName(
                    it.distanceM,
                )} ${formatDuration(it.timeSec.roundToLong())}, ${it.date.format(Dates.dayMonth)}"
            }
        }
    items += ChecklistItem("Fitness anchor", anchor, "a race result or a hard effort")
    if (state.planType != PlanType.POST_RACE && state.currentVolume.text.isBlank() && state.currentVolumeValue == null) {
        items += ChecklistItem("Starting weekly volume", null, "your starting weekly volume")
    }
    return items
}

/**
 * Why Create cannot write yet, as the line beside the buttons says it (DESIGN "Plan builder"); null while it can or a
 * write is running. Before a preview: the first item [checklist] still needs, else the first field error, else why the
 * plan is blocked, else that the preview is building; with one, a missing plan name.
 */
fun createBlockedReason(
    state: GeneratorState,
    checklist: List<ChecklistItem>,
): String? =
    when {
        state.writing || state.canWrite -> null
        state.loading -> "Reading the athlete's runs from intervals.icu…"
        state.preview == null ->
            checklist.firstOrNull { !it.done }?.let { "Add ${it.need} to create the plan." }
                ?: state.fieldErrors
                    .filterKeys { it != GeneratorFields.NAME }
                    .values
                    .firstOrNull()
                ?: (state.validation as? PlanValidation.Blocked)?.message
                ?: "The preview is building."
        state.name.isBlank() -> "Add a plan name to create the plan."
        else -> null
    }

/** [label] as it reads mid-sentence: `half marathon`, while `5K` keeps its capital. */
internal fun inSentence(label: String): String =
    if (label.length > 1 && label[1].isLowerCase()) label.replaceFirstChar { it.lowercase() } else label
