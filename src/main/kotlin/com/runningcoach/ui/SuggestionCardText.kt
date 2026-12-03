package com.runningcoach.ui

import com.runningcoach.app.shortReason
import com.runningcoach.domain.DATE_LOCALE
import com.runningcoach.domain.ProposedChange
import com.runningcoach.domain.Rule
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.WORKOUT_ADVISORY_NOTICE
import com.runningcoach.domain.WorkoutKind
import java.time.format.TextStyle

/** What the threshold confirmation must say about what changes and what does not (SPEC AC 88). */
internal const val THRESHOLD_CONFIRM_TEXT =
    "Workouts carry explicit pace ranges and will not change. Zone colouring of past runs will change."

/** The card's main button: Accept, "Set goal" (a goal card with no goal set, SPEC AC 86) or none for an advisory. */
internal enum class CardButton { ACCEPT, SET_GOAL, NONE }

/** The main button for [s], decided by its action alone. */
internal fun cardButton(s: Suggestion): CardButton =
    when (s.action) {
        null -> CardButton.NONE
        SuggestionAction.SetGoal -> CardButton.SET_GOAL
        SuggestionAction.WorkoutEdit, is SuggestionAction.StoreGoal, is SuggestionAction.WriteThreshold -> CardButton.ACCEPT
    }

/**
 * [s]'s plain-language title, on its card and in the dashboard preview, with volumes in the user's display [units]
 * (SPEC AC 117): the verb of the change it proposes, the target's weekday and kind, and the key change, as in "Trim
 * Tuesday's easy run to 3.4 mi". A threshold card states the pace change; a suggestion with no proposed workout states
 * its value change, else the reason's first sentence.
 */
internal fun cardTitle(
    s: Suggestion,
    units: Units,
): String {
    s.threshold?.let { return "Run threshold pace ${pace(it.settingSecPerMi, units)} → ${units.pace(it.tPaceSecPerMi)}" }
    val after = s.after
    if (s.before == null || after == null) {
        return if (s.currentValue != null && s.proposedValue != null) "${s.currentValue} → ${s.proposedValue}" else shortReason(s)
    }
    val kind = kindName(s.targetKind)
    val workout = s.targetDate?.let { "${it.dayOfWeek.getDisplayName(TextStyle.FULL, DATE_LOCALE)}'s $kind" } ?: "the $kind"
    val volume = s.afterVolume?.let { v -> s.volumeUnit?.let { units.volume(it, v) } } ?: after.name
    val title =
        when (s.change) {
            ProposedChange.TRIM -> "trim $workout to $volume"
            ProposedChange.SHORTEN -> "shorten $workout to $volume"
            ProposedChange.EASE -> "ease $workout to $volume"
            ProposedChange.EASE_SESSION -> "ease $workout to ${after.name}"
            ProposedChange.RUN_AT_T -> "run $workout at T pace"
            ProposedChange.RUN_EASY -> "run $workout easy"
            ProposedChange.DROP_HILLS -> "drop the hill sprints from $workout"
            null -> "change $workout to ${after.name}"
        }
    return title.replaceFirstChar { it.uppercase() }
}

/** How a title names a workout of [kind]. */
private fun kindName(kind: WorkoutKind?): String =
    when (kind) {
        WorkoutKind.EASY -> "easy run"
        WorkoutKind.LONG -> "long run"
        WorkoutKind.QUALITY -> "session"
        WorkoutKind.RACE -> "race"
        null -> "workout"
    }

/** [s]'s category tag, from its rule's entry in the rule table (SPEC AC 120). */
internal fun categoryTag(s: Suggestion): String = Rule.of(s.ruleId)?.category ?: s.ruleId

/**
 * The muted line under [s]'s title. [onCard], the card's meta line (SPEC AC 120): its rule, its target's date when it
 * has one, and "advisory" unless writable, as in "§6 rule 3 · Thu 10 Dec". Otherwise the dashboard preview's (SPEC AC
 * 107): its short reason and whether it can be accepted.
 */
internal fun suggestionMeta(
    s: Suggestion,
    onCard: Boolean = false,
): String {
    val acceptance = if (s.writable) ACTIONABLE else ADVISORY
    return if (onCard) {
        listOfNotNull(s.ruleId, s.targetDate?.format(Dates.weekdayDayMonth), acceptance.takeUnless { s.writable }).joinToString(" · ")
    } else {
        "${shortReason(s)} · $acceptance"
    }
}

private const val ACTIONABLE = "actionable"
private const val ADVISORY = "advisory"

/** The notice on advisory card [s], saying where its change can be made instead (SU-6), from its rule's entry in the rule table. */
internal fun advisoryNotice(s: Suggestion): String = Rule.of(s.ruleId)?.advisoryNotice ?: WORKOUT_ADVISORY_NOTICE

/** The confirmation of threshold [write]: the change in [units], then what it does to workouts and past runs. */
internal fun thresholdConfirmText(
    write: SuggestionAction.WriteThreshold,
    units: Units,
): String =
    "intervals.icu's Run threshold pace, shared by Run, TrailRun and VirtualRun, changes from ${pace(write.settingSecPerMi, units)} " +
        "to ${units.pace(write.tPaceSecPerMi)}. $THRESHOLD_CONFIRM_TEXT"

/** [secPerMi] in [units], or "not set". */
private fun pace(
    secPerMi: Double?,
    units: Units,
): String = secPerMi?.let(units::pace) ?: "not set"
