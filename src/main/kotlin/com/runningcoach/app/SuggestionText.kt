package com.runningcoach.app

import com.runningcoach.domain.DATE_LOCALE
import com.runningcoach.domain.MISSING
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.WEEKDAY_DAY_MONTH
import com.runningcoach.domain.WorkoutKind
import java.time.format.TextStyle

/**
 * A suggestion's plain-language title, on its card and in the dashboard preview (SPEC AC 117): the rule's verb, the
 * target's weekday and kind, and the key change, as in "Trim Tuesday's easy run to 3.4 mi". A suggestion with no
 * proposed workout states its value change, else the reason's first sentence.
 */
fun suggestionTitle(s: Suggestion): String {
    val after = s.after
    if (s.before == null || after == null) {
        return if (s.currentValue != null && s.proposedValue != null) "${s.currentValue} → ${s.proposedValue}" else shortReason(s)
    }
    val kind = kindName(s.targetKind)
    val workout = s.targetDate?.let { "${it.dayOfWeek.getDisplayName(TextStyle.FULL, DATE_LOCALE)}'s $kind" } ?: "the $kind"
    val volume = s.afterVolume ?: after.name
    val title =
        when (s.ruleId) {
            RuleIds.rule(0) -> "ease $workout to $volume"
            RuleIds.rule(1) -> "trim $workout to $volume"
            RuleIds.rule(2) -> "shorten $workout to $volume"
            RuleIds.rule(3) -> "ease $workout to ${after.name}"
            RuleIds.rule(4) -> "run $workout at T pace"
            RuleIds.rule(6) -> "run $workout easy"
            RuleIds.rule(7) -> "drop the hill sprints from $workout"
            RuleIds.rule(8) -> if (s.targetKind == WorkoutKind.QUALITY) "run $workout easy" else "shorten $workout to $volume"
            else -> "change $workout to ${after.name}"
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

/** [s]'s category tag, from its rule (SPEC AC 120). */
fun categoryTag(s: Suggestion): String =
    when (s.ruleId) {
        RuleIds.rule(0) -> "Layoff"
        RuleIds.rule(1), RuleIds.rule(5) -> "Volume"
        RuleIds.rule(2) -> "Long run"
        RuleIds.rule(3), RuleIds.rule(4), RuleIds.rule(6) -> "Quality"
        RuleIds.rule(7), RuleIds.rule(8), RuleIds.INJURY_CONFIRM -> "Injury"
        RuleIds.THRESHOLD -> "Threshold"
        else -> s.ruleId
    }

/** [s]'s meta line, "§6 rule 3 · Thu 10 Dec": its rule, its target's date when it has one, and "advisory" unless writable (SPEC AC 120). */
fun metaLine(s: Suggestion): String =
    listOfNotNull(s.ruleId, s.targetDate?.format(WEEKDAY_DAY_MONTH), ADVISORY.takeUnless { s.writable }).joinToString(" · ")

private const val ADVISORY = "advisory"

/** [s]'s reason cut to its first sentence, without the full stop. */
fun shortReason(s: Suggestion): String = s.reason.substringBefore(". ").removeSuffix(".")

/** [s]'s value change as `current → proposed`; a missing side reads as a dash. */
fun valueChange(s: Suggestion): String = "${s.currentValue ?: MISSING} → ${s.proposedValue ?: MISSING}"

/** A self-contained prompt for any AI assistant: the rule, its reason and the workout before and after. */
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
    }.trim()
