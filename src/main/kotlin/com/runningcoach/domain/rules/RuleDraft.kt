package com.runningcoach.domain.rules

import com.runningcoach.domain.ClassifiedWorkout
import com.runningcoach.domain.StepNode

/**
 * One rule's proposal before the engine turns it into a suggestion. [target] and [afterSteps] describe a workout
 * edit; an advisory has neither and states [currentValue]/[proposedValue]. Drafts of one rule sharing a [groupKey]
 * come from one action; [comparedValues] are the inputs the rule compared, part of the fingerprint.
 */
internal data class RuleDraft(
    val ruleId: String,
    val reason: String,
    val citation: String,
    val target: ClassifiedWorkout?,
    val afterSteps: List<StepNode>?,
    val currentValue: String?,
    val proposedValue: String?,
    val groupKey: String?,
    val comparedValues: List<String>,
)
