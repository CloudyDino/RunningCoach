package com.runningcoach.app

import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.VerificationReport

sealed interface AcceptResult {
    /** The edit was written and the folder read back passed every check; [written] lists each changed object (AC 102). */
    data class Success(
        val written: List<WrittenObject>,
        val report: VerificationReport,
    ) : AcceptResult

    /** The edit was written but the folder read back failed [failingChecks]; nothing was written after (AC 103). */
    data class VerificationFailed(
        val written: List<WrittenObject>,
        val report: VerificationReport,
    ) : AcceptResult {
        val failingChecks: List<String> get() = report.failing.map { it.name }
    }

    /** [failedCall] failed and nothing was written after it; [written] lists what was written before it (AC 100). */
    data class Failure(
        val failedCall: String,
        val written: List<WrittenObject>,
        val message: String,
    ) : AcceptResult

    /** The suggestion cannot be written, for [reason]; no request was sent. */
    data class NotWritable(
        val reason: String,
    ) : AcceptResult

    /** Another write for the selected athlete was in flight; nothing was sent (AC 101). */
    data object Busy : AcceptResult
}

/** Writes an accepted suggestion back to its plan workout in the owner's library and verifies the folder afterwards. */
class AcceptService(
    private val session: AthleteSession,
    private val verifier: VerificationRunner,
) {
    /** Why [suggestion] cannot be written, or null when it can; sends no write request (AC 104). */
    private suspend fun notWritable(suggestion: Suggestion): AcceptResult.NotWritable? {
        if (!suggestion.writable) return AcceptResult.NotWritable("the suggestion is advisory only")
        if (suggestion.after == null || suggestion.targetWorkoutId == null) {
            return AcceptResult.NotWritable("the suggestion has no workout edit")
        }
        val date = suggestion.targetDate
        if (date == null || date < session.today()) return AcceptResult.NotWritable(PAST_WORKOUT_REASON)
        return null
    }

    companion object {
        /** [AcceptResult.NotWritable.reason] for a workout dated before today, or undated (AC 104). */
        const val PAST_WORKOUT_REASON = "workout is dated before today"
    }
}
