package com.runningcoach.ui

import com.runningcoach.app.shortReason
import com.runningcoach.app.suggestionTitle
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction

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

/** [s]'s card title; a threshold card's in the user's display [units], the one unit of the whole card. */
internal fun cardTitle(
    s: Suggestion,
    units: Units,
): String =
    s.threshold?.let { "Run threshold pace ${pace(it.settingSecPerMi, units)} → ${units.pace(it.tPaceSecPerMi)}" } ?: suggestionTitle(s)

/** The muted line under [s]'s title in the dashboard preview: its short reason and whether it can be accepted (SPEC AC 107). */
internal fun suggestionMeta(s: Suggestion): String = "${shortReason(s)} · ${if (s.writable) "actionable" else "advisory"}"

/**
 * The notice on advisory card [s], saying where its change can be made instead (SU-6): a threshold card's rests on the
 * fitness anchor, any other's on the workout in intervals.icu.
 */
internal fun advisoryNotice(s: Suggestion): String =
    if (s.ruleId == RuleIds.THRESHOLD) {
        "Advisory only: change the fitness anchor on the Plan page to apply it."
    } else {
        "Advisory only: RunningCoach will not write this change; make it in intervals.icu to apply it."
    }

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
