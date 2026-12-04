package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Realigner
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.SuggestionAction

/**
 * The automatic Realign card (SPEC AC 133, 147, 235): after rule 0's layoff, while its return window reaches today, the
 * applied plan built here realigned as of today, unless it was already realigned around that layoff.
 */
internal object RealignRule {
    fun drafts(input: AnalysisInput): List<RuleDraft> {
        if (input.realignInput == null) return emptyList()
        val layoff = LayoffRule.layoff(input)?.takeUnless { input.planIntent.realignedAround(it) } ?: return emptyList()
        val proposal = Realigner.propose(input)
        val days = "${layoff.days} missed days (${layoff.first} to ${layoff.last})"
        val rebuilt =
            if (proposal.shifted != null) {
                "its workouts move later by whole weeks"
            } else {
                "it is rebuilt from ${if (input.firstChangeableDay == input.today) "today" else "tomorrow"} from your current fitness"
            }
        return listOf(
            RuleDraft(
                ruleId = RuleIds.REALIGN,
                reason = "Realign the plan after $days: $rebuilt, returning first with easy running.",
                citation = LayoffRule.CITATION,
                target = null,
                afterSteps = null,
                currentValue = null,
                proposedValue = null,
                groupKey = null,
                comparedValues = Realigner.comparedValues(layoff),
                // The card shows the proposal's diff and notes itself.
                action = SuggestionAction.Realign(proposal),
            ),
        )
    }
}
