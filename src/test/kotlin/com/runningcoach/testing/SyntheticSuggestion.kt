package com.runningcoach.testing

import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.WorkoutSnapshot
import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

/**
 * A synthetic [Suggestion] for tests that only read it: rule [ruleId], workout [targetWorkoutId] on [targetDate], and
 * whatever else a test sets; every other field empty.
 */
fun syntheticSuggestion(
    ruleId: String = "R4",
    fingerprint: String = "fp",
    reason: String = "Synthetic reason. More.",
    citation: String = "Synthetic citation",
    targetWorkoutId: Long? = 12,
    targetDate: LocalDate? = LocalDate.of(2027, 3, 4),
    writable: Boolean = true,
    before: WorkoutSnapshot? = null,
    after: WorkoutSnapshot? = null,
    currentValue: String? = null,
    proposedValue: String? = null,
    action: SuggestionAction? = null,
    advisoryReason: String? = null,
): Suggestion =
    Suggestion(
        ruleId = ruleId,
        reason = reason,
        citation = citation,
        targetWorkoutId = targetWorkoutId,
        targetDate = targetDate?.toKotlinLocalDate(),
        groupId = null,
        writable = writable,
        before = before,
        after = after,
        currentValue = currentValue,
        proposedValue = proposedValue,
        fingerprint = fingerprint,
        action = action,
        advisoryReason = advisoryReason,
    )
