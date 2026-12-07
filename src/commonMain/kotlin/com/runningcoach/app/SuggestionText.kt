package com.runningcoach.app

import com.runningcoach.domain.MISSING
import com.runningcoach.domain.Suggestion

/** How a plan diff row shows a workout the revision removes (SPEC AC 62): [com.runningcoach.domain.PlanDiffLine.proposed] null. */
const val REMOVED_WORKOUT = "(removed)"

/** [s]'s reason cut to its first sentence, without the full stop. */
fun shortReason(s: Suggestion): String = s.reason.substringBefore(". ").removeSuffix(".")

/** [s]'s value change as `current → proposed`; a missing side reads as a dash. */
fun valueChange(s: Suggestion): String = "${s.currentValue ?: MISSING} → ${s.proposedValue ?: MISSING}"

/** A self-contained prompt for any AI assistant: the rule, its reason, and the workout before and after or the plan rows it changes. */
fun aiPrompt(s: Suggestion): String =
    buildString {
        appendLine("Explain this running-plan suggestion in plain words and say whether you agree.")
        appendLine("Rule: ${s.ruleId}")
        appendLine("Reason: ${s.reason}")
        appendLine("Source: ${s.citation}")
        s.targetDate?.let { appendLine("Workout date: $it") }
        s.before?.let { appendLine("Workout now:\n${it.name}\n${it.text}") }
        s.after?.let { appendLine("Proposed workout:\n${it.name}\n${it.text}") }
        if (s.currentValue != null || s.proposedValue != null) appendLine("Change: ${valueChange(s)}")
        s.planDiff.forEach { appendLine("${it.label}: ${it.now} → ${it.proposed ?: REMOVED_WORKOUT}") }
        s.notes.forEach(::appendLine)
    }.trim()
