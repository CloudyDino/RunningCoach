package com.runningcoach.app

import com.runningcoach.data.DeletedWorkoutRecord
import kotlinx.serialization.Serializable

/** How far a browser deletion got: nothing sent, its event removal possibly sent, or its folder removal possibly sent. */
object WorkoutDeletePhase {
    const val CHECKING = "CHECKING"
    const val EVENT = "EVENT"
    const val WORKOUT = "WORKOUT"

    val ALL = setOf(CHECKING, EVENT, WORKOUT)
}

/**
 * A browser deletion of folder [folderId]'s workout [workoutId] whose requests may still be executing upstream. It
 * reserves the workout, its known calendar event [eventId] and the plan record from before the first read; [deletion]
 * is the plan record's entry once the event removal starts.
 */
@Serializable
data class PendingWorkoutDelete(
    val id: String,
    val athleteId: String,
    val ownerId: String,
    val folderId: Long,
    val workoutId: Long,
    val eventId: Long? = null,
    val phase: String = WorkoutDeletePhase.CHECKING,
    val deletion: DeletedWorkoutRecord? = null,
)

/** Persists a deletion before its first request and keeps it until its outcome is established. */
interface WorkoutDeleteRecovery {
    /** [athleteId]'s pending deletions, or every athlete's when null. */
    suspend fun pending(athleteId: String? = null): List<PendingWorkoutDelete>

    /** Reserves the workout and [eventId]; null when an unresolved operation conflicts. */
    suspend fun begin(
        athleteId: String,
        ownerId: String,
        folderId: Long,
        workoutId: Long,
        eventId: Long?,
    ): PendingWorkoutDelete?

    /** Records that [phase]'s request is about to be sent; null when refused. */
    suspend fun advance(
        pending: PendingWorkoutDelete,
        phase: String,
        deletion: DeletedWorkoutRecord?,
    ): PendingWorkoutDelete?

    suspend fun finish(pending: PendingWorkoutDelete): Boolean

    suspend fun <T> withPending(
        pending: PendingWorkoutDelete,
        block: suspend () -> T,
    ): T
}

internal expect fun defaultWorkoutDeleteRecovery(): WorkoutDeleteRecovery?
