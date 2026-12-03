package com.runningcoach.ui

import com.runningcoach.app.suggestionTitle
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.ThresholdBasis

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
): String = s.threshold?.let { "Run threshold pace ${setting(it, units)} → ${units.pace(it.tPaceSecPerMi)}" } ?: suggestionTitle(s)

/** The confirmation of a threshold write from [basis]: the change in [units], then what it does to workouts and runs. */
internal fun thresholdConfirmText(
    basis: ThresholdBasis,
    units: Units,
): String =
    "intervals.icu's Run threshold pace, shared by Run, TrailRun and VirtualRun, changes from ${setting(basis, units)} to " +
        "${units.pace(basis.tPaceSecPerMi)}. $THRESHOLD_CONFIRM_TEXT"

private fun setting(
    basis: ThresholdBasis,
    units: Units,
): String = basis.settingSecPerMi?.let(units::pace) ?: "not set"
