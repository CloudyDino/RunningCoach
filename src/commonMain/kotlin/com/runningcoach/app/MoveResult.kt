package com.runningcoach.app

import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.MoveCheckResult
import com.runningcoach.domain.VerificationReport
import kotlinx.datetime.LocalDate

/** A checked move, ready to show; or why the plan's workouts cannot be moved; or what could not be read. */
sealed interface MovePreviewResult {
    data class Ready(
        val preview: MovePreview,
    ) : MovePreviewResult

    data class Disabled(
        val reason: String,
    ) : MovePreviewResult

    data class Failure(
        val message: String,
    ) : MovePreviewResult
}

/**
 * The move of folder [folderId]'s workout [sourceWorkoutId] to [destination] for [athleteId], with its [check];
 * [snapshotFingerprint] stands for every input the check read, every event field the move overwrites and the check
 * itself, so Save writes only while all of them are unchanged (move SPEC AC 88). Save never writes from [check]: it
 * checks the move again under the lock and writes that check, once it equals this one. [lapsing] are the moved sessions'
 * accepted deviations that apply now, which lapse on their new dates (AC 126).
 */
data class MovePreview(
    val folderId: Long,
    val athleteId: String,
    val sourceWorkoutId: Long,
    val destination: LocalDate,
    val check: MoveCheckResult,
    val snapshotFingerprint: String,
    val lapsing: List<AcceptedDeviation> = emptyList(),
)

sealed interface MoveSaveResult {
    /** Written, and read back as written. */
    data class Success(
        val report: VerificationReport,
    ) : MoveSaveResult

    /**
     * Written, but the read-back failed a check; nothing was written after it. A browser move with a [warning] stays
     * pending until it is reconciled.
     */
    data class VerificationFailed(
        val report: VerificationReport,
        val warning: String? = null,
    ) : MoveSaveResult

    /**
     * [failedCall] failed; [message] says what was written, restored or left disagreeing. An [uncertain] browser move may
     * still arrive and stays pending until it is reconciled.
     */
    data class Failure(
        val failedCall: String,
        val message: String,
        val uncertain: Boolean = false,
    ) : MoveSaveResult

    /** An input changed since the preview: nothing was written, and [refreshedPreview] is the move checked again. */
    data class Stale(
        val refreshedPreview: MovePreview,
    ) : MoveSaveResult

    /** The move may not be written, for [reason]; nothing was sent. */
    data class NotWritable(
        val reason: String,
    ) : MoveSaveResult

    /** Another write for the athlete was in flight; nothing was sent (AC 87). */
    data object Busy : MoveSaveResult
}
