package com.runningcoach.app

import com.runningcoach.data.DeletedWorkoutRecord
import kotlinx.datetime.LocalDate

private fun unavailable(): Nothing = throw CalendarEditRecoveryException("Browser write recovery is not configured; no change was sent.")

/** Refuses every browser move until [BrowserCalendarEdits] supplies durable recovery. */
internal actual fun defaultMoveRecovery(): MoveRecovery? =
    object : MoveRecovery {
        override suspend fun pending(athleteId: String?): List<PendingMove> = unavailable()

        override suspend fun begin(
            athleteId: String,
            ownerId: String,
            folderId: Long,
            sourceWorkoutId: Long,
            destination: LocalDate,
            slots: List<Long>,
        ): PendingMove = unavailable()

        override suspend fun expand(
            pending: PendingMove,
            next: PendingMove,
        ): PendingMove = unavailable()

        override suspend fun finish(pending: PendingMove): Boolean = unavailable()

        override suspend fun <T> withPending(
            pending: PendingMove,
            block: suspend () -> T,
        ): T = unavailable()
    }

/** Refuses every browser deletion until [BrowserCalendarEdits] supplies durable recovery. */
internal actual fun defaultWorkoutDeleteRecovery(): WorkoutDeleteRecovery? =
    object : WorkoutDeleteRecovery {
        override suspend fun pending(athleteId: String?): List<PendingWorkoutDelete> = unavailable()

        override suspend fun begin(
            athleteId: String,
            ownerId: String,
            folderId: Long,
            workoutId: Long,
            eventId: Long?,
        ): PendingWorkoutDelete = unavailable()

        override suspend fun advance(
            pending: PendingWorkoutDelete,
            phase: String,
            deletion: DeletedWorkoutRecord?,
        ): PendingWorkoutDelete = unavailable()

        override suspend fun finish(pending: PendingWorkoutDelete): Boolean = unavailable()

        override suspend fun <T> withPending(
            pending: PendingWorkoutDelete,
            block: suspend () -> T,
        ): T = unavailable()
    }
