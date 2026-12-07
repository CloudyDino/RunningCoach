package com.runningcoach.app

import com.runningcoach.domain.DeleteCheckResult
import com.runningcoach.domain.VerificationReport
import kotlinx.datetime.LocalDate

/** A checked deletion, ready to show; or why the workout may not be deleted; or what could not be read. */
sealed interface DeletePreviewResult {
    data class Ready(
        val preview: DeletePreview,
    ) : DeletePreviewResult

    data class Disabled(
        val reason: String,
    ) : DeletePreviewResult

    data class Failure(
        val message: String,
    ) : DeletePreviewResult
}

/**
 * The deletion of folder [folderId]'s workout [workoutId], titled [title] and dated [date], for [athleteId] as selected
 * at selection epoch [selection], with its calendar event [eventId] (null when none was found on its date) and its
 * [check]. [snapshotFingerprint] stands for everything the check read, the event's every field and the athlete and
 * epoch it was shown for (availability SPEC-4), so the deletion is sent only while all of them read the same again.
 */
data class DeletePreview(
    val folderId: Long,
    val athleteId: String,
    val selection: Long,
    val workoutId: Long,
    val title: String,
    val date: LocalDate,
    val eventId: Long?,
    val check: DeleteCheckResult,
    val snapshotFingerprint: String,
)

sealed interface DeleteResult {
    /** Both removed, and read back gone. */
    data class Success(
        val report: VerificationReport,
    ) : DeleteResult

    /**
     * Both removals answered, but the read-back found one still there. A browser deletion with a [warning] stays pending
     * until it is reconciled.
     */
    data class VerificationFailed(
        val report: VerificationReport,
        val warning: String? = null,
    ) : DeleteResult

    /** The calendar event is gone and the deletion recorded, but the folder still holds the workout; it may be retried. */
    data class FolderFailed(
        val message: String,
    ) : DeleteResult

    /**
     * [message] says what failed and what, if anything, was removed. An [uncertain] browser deletion may still arrive and
     * stays pending until it is reconciled.
     */
    data class Failure(
        val message: String,
        val uncertain: Boolean = false,
    ) : DeleteResult

    /** An input changed since the check: nothing was sent, and [refreshedPreview] is the deletion checked again. */
    data class Stale(
        val refreshedPreview: DeletePreview,
    ) : DeleteResult

    /** The deletion may not be sent, for [reason]; nothing was sent. */
    data class NotWritable(
        val reason: String,
    ) : DeleteResult

    /** Another write for the athlete was in flight; nothing was sent. */
    data object Busy : DeleteResult
}
