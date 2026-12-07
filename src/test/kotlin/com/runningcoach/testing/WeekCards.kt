package com.runningcoach.testing

import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.WeekEdit
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.leaves

/** Rule 1's week cards among these suggestions (DOMAIN "§6 rule 1"): one per over-limit week, titled by it. */
fun List<Suggestion>.weekCards(): List<Suggestion> = filter { it.ruleId == RuleIds.rule(1) && it.title?.startsWith("Week of ") == true }

/** Every workout rule 1's week cards among these suggestions change, card by card. */
fun List<Suggestion>.weekEdits(): List<WeekEdit> = weekCards().flatMap { it.weekEdits }

/** The ids of the workouts rule 1's week cards among these suggestions change. */
fun List<Suggestion>.weekEditIds(): List<Long> = weekEdits().map { it.workoutId }

/** The edited workout's steps in execution order. */
fun WeekEdit.afterLeaves(): List<LeafStep> = WorkoutDoc(checkNotNull(after.steps)).leaves()
