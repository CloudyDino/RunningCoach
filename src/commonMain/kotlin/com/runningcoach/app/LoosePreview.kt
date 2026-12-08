package com.runningcoach.app

import com.runningcoach.domain.LooseEditCheck
import com.runningcoach.domain.MoveChange
import com.runningcoach.domain.MoveViolation
import com.runningcoach.domain.VerificationReport
import kotlinx.datetime.LocalDate

/** A checked move or deletion of a calendar workout, ready to show; or why it may not be offered; or what could not be read. */
sealed interface LoosePreviewResult {
    data class Ready(
        val preview: LoosePreview,
    ) : LoosePreviewResult

    data class Disabled(
        val reason: String,
    ) : LoosePreviewResult

    data class Failure(
        val message: String,
    ) : LoosePreviewResult
}

/**
 * The move to [destination], or with none the deletion, of [athleteId]'s calendar workout [eventId], titled [title] and
 * dated [date], that is not part of a plan (DOMAIN "Moving and deleting calendar workouts"), as selected at selection
 * epoch [selection]: its [check] (hard blocks and a swap partner) and the calendar-workout findings it would bring
 * ([warnings]), which only warn. [snapshotFingerprint] stands for every event field it writes or restores and everything
 * its hard blocks read, so it is written only while all of them read the same again.
 */
data class LoosePreview(
    val athleteId: String,
    val selection: Long,
    val eventId: Long,
    val title: String,
    val date: LocalDate,
    val destination: LocalDate?,
    val check: LooseEditCheck,
    val warnings: List<MoveViolation>,
    val snapshotFingerprint: String,
) {
    /** Whether this is a deletion. */
    val delete: Boolean get() = destination == null

    /** The sessions it moves: one, or a swap's two. */
    val changes: List<MoveChange> get() = check.changes
}

sealed interface LooseSaveResult {
    /** Written, and read back as written; for a deletion, the event read back gone. */
    data class Success(
        val report: VerificationReport,
    ) : LooseSaveResult

    /** [failedCall] failed; [message] says what was written, restored, or could not be told. */
    data class Failure(
        val failedCall: String,
        val message: String,
    ) : LooseSaveResult

    /** What was read changed since the preview: nothing was sent, and [refreshedPreview] is the edit checked again. */
    data class Stale(
        val refreshedPreview: LoosePreview,
    ) : LooseSaveResult

    /** The edit may not be sent, for [reason]; nothing was sent. */
    data class NotWritable(
        val reason: String,
    ) : LooseSaveResult

    /** Another write for the athlete was in flight; nothing was sent. */
    data object Busy : LooseSaveResult
}
