package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/** Whether a live accepted deviation acknowledges a finding on the given workout and date. */
internal fun acknowledgesDeviation(
    live: List<AcceptedDeviation>,
    rule: Rule,
    workoutId: Long?,
    date: LocalDate?,
    intent: PlanIntent?,
): Boolean =
    live.any { d ->
        val answers =
            when (rule) {
                Rule.R1, Rule.R2, Rule.R3, Rule.R6 -> d.label == rule.checkName
                Rule.R4 -> d.label == rule.checkName || d.label == MoveLabels.RACE_TAPER
                Rule.R5 -> intent != null && d.label == rule.checkName(intent)
                Rule.AWAY -> d.label == MoveLabels.UNAVAILABLE_DAY
                Rule.LIMITED -> d.label == MoveLabels.LIMITED_DAY
                else -> false
            }
        answers &&
            when {
                rule == Rule.R1 -> date != null && mondayOnOrBefore(date) == (d.weekMonday ?: mondayOnOrBefore(d.date))
                workoutId != null -> workoutId in d.covered
                else -> rule.checkName != null && d.targets.isEmpty() && d.weekMonday == date?.let(::mondayOnOrBefore)
            }
    }
