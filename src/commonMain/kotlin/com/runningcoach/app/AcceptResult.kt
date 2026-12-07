package com.runningcoach.app

import com.runningcoach.domain.VerificationReport

sealed interface AcceptResult {
    /**
     * The edit was written and the folder read back passed every check; [written] lists each changed object (AC 102).
     * [warning] says what of the app's own record could not be updated after it.
     */
    data class Success(
        val written: List<WrittenObject>,
        val report: VerificationReport,
        val warning: String? = null,
    ) : AcceptResult

    /** The edit was written but the folder read back failed [failingChecks]; nothing was written after (AC 103). */
    data class VerificationFailed(
        val written: List<WrittenObject>,
        val report: VerificationReport,
        val warning: String? = null,
    ) : AcceptResult {
        val failingChecks: List<String> get() = report.failing.map { it.name }
    }

    /** [failedCall] failed; [written] lists what was written before it (AC 100), [uncertain] what it may still have changed. */
    data class Failure(
        val failedCall: String,
        val written: List<WrittenObject>,
        val message: String,
        val uncertain: List<WrittenObject> = emptyList(),
    ) : AcceptResult

    /** The suggestion cannot be written, for [reason]; no request was sent. */
    data class NotWritable(
        val reason: String,
    ) : AcceptResult

    /** Another write for the selected athlete was in flight; nothing was sent (AC 101). */
    data object Busy : AcceptResult

    /** The folder changed since the analysis the suggestion came from; nothing was written, and it must be analysed again. */
    data object Stale : AcceptResult
}
