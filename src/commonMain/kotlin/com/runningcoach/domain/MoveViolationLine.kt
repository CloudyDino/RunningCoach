package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/** Render the first distinct finding clauses under a move violation's tag. */
internal fun moveViolationLine(
    monday: LocalDate?,
    reasons: List<String>,
): String {
    val week = monday?.let { "In the week of ${formatEnglishWeekdayDate(it)}" } ?: "Across the plan's weeks"
    val figures =
        reasons
            .map { it.substringBefore(": ") }
            .distinct()
            .take(2)
            .joinToString("; ")
    return when {
        figures.isEmpty() -> week
        figures.startsWith("Week of") -> figures
        else -> "$week: ${figures.replaceFirstChar(Char::lowercase)}"
    }
}
