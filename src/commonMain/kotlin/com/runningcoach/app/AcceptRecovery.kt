package com.runningcoach.app

import com.runningcoach.data.EventUpdateDto
import com.runningcoach.data.WorkoutUpdateDto
import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable

/**
 * An Accept's PUT of the applied plan's calendar event [eventId] on [date]: the body it sends, and [before], the event's
 * name, description and plan links as the Accept read them.
 */
@Serializable
data class PendingAcceptEvent(
    val eventId: Long,
    val date: LocalDate,
    val after: EventUpdateDto,
    val before: EventUpdateDto,
)

/**
 * A browser Accept whose requests may still be executing upstream. It reserves the library workout, the plan record and
 * the analysis calendar window (from [analysedToday]) before the first read; once checked it is expanded with
 * [workoutPut] and, for the applied plan, [event], both before the first PUT. [restoring] is recorded before the workout
 * is put back, which happens only once its PUT is known to have landed and before the event PUT is sent.
 * [eventSkipped] is recorded instead of sending the event PUT when the event already holds the edit, so every event PUT
 * sent starts from the event as before. Settling does not read it, as a skipped event reads as written whether or not
 * it was recorded; it records that no event PUT was sent, and the journal refuses to drop it. Without [workoutPut]
 * nothing was sent.
 */
@Serializable
data class PendingAccept(
    val id: String,
    val athleteId: String,
    val ownerId: String,
    val folderId: Long,
    val workoutId: Long,
    val analysedToday: LocalDate? = null,
    val workoutPut: PendingWorkoutPut? = null,
    val event: PendingAcceptEvent? = null,
    val restoring: Boolean = false,
    val eventSkipped: Boolean = false,
) {
    /** Whether a write may have been sent. */
    val sending: Boolean get() = workoutPut != null
}

/** Persists a browser Accept before its first request and keeps it until its outcome is established. */
interface AcceptRecovery {
    /** [athleteId]'s pending Accepts, or every athlete's when null. */
    suspend fun pending(athleteId: String? = null): List<PendingAccept>

    /** Reserves folder [folderId]'s workout [workoutId] for [athleteId]; null when an unresolved operation conflicts. */
    suspend fun begin(
        athleteId: String,
        ownerId: String,
        folderId: Long,
        workoutId: Long,
        analysedToday: LocalDate?,
    ): PendingAccept?

    /** Records [next], the same Accept with its writes or its restore, before the request is sent; null when refused. */
    suspend fun expand(
        pending: PendingAccept,
        next: PendingAccept,
    ): PendingAccept?

    suspend fun finish(pending: PendingAccept): Boolean

    suspend fun <T> withPending(
        pending: PendingAccept,
        block: suspend () -> T,
    ): T
}

@Serializable
enum class PendingAcceptTarget {
    WORKOUT,
    EVENT,
}

/** One intended browser write in a week or calendar-workout Accept, recorded before the batch starts. */
@Serializable
data class PendingAcceptWrite(
    val target: PendingAcceptTarget,
    val id: Long,
    val date: LocalDate,
    val workoutAfter: WorkoutUpdateDto? = null,
    val workoutBefore: WorkoutUpdateDto? = null,
    val eventAfter: EventUpdateDto? = null,
    val eventBefore: EventUpdateDto? = null,
)

/**
 * A browser week/calendar Accept. Every target and payload is journaled before the first PUT. Progress records which
 * writes have answered; an in-flight write is never resent after interruption.
 */
@Serializable
data class PendingAcceptBatch(
    val id: String,
    val athleteId: String,
    val ownerId: String,
    val folderId: Long? = null,
    val planResourceFolderId: Long? = folderId,
    val analysedToday: LocalDate? = null,
    val workoutIds: List<Long> = emptyList(),
    val eventIds: List<Long> = emptyList(),
    val dates: List<LocalDate>,
    val writes: List<PendingAcceptWrite> = emptyList(),
    val completedWrites: Int = 0,
    val inFlightWrite: Int? = null,
)

/** Durable recovery for browser Accepts that affect more than one resource or a loose calendar event. */
interface AcceptBatchRecovery {
    suspend fun pending(athleteId: String? = null): List<PendingAcceptBatch>

    suspend fun begin(pending: PendingAcceptBatch): PendingAcceptBatch?

    suspend fun expand(
        pending: PendingAcceptBatch,
        next: PendingAcceptBatch,
    ): PendingAcceptBatch?

    suspend fun advance(
        pending: PendingAcceptBatch,
        next: PendingAcceptBatch,
    ): PendingAcceptBatch?

    suspend fun finish(pending: PendingAcceptBatch): Boolean

    suspend fun <T> withPending(
        pending: PendingAcceptBatch,
        block: suspend () -> T,
    ): T
}

/** Browser safety history for an Accept is unavailable, invalid or held by an earlier write. */
class AcceptRecoveryException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** Null on desktop, which restores instead; in the browser, a recovery that refuses until one is configured. */
internal expect fun defaultAcceptRecovery(): AcceptRecovery?
