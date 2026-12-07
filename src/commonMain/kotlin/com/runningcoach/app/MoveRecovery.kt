package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.EventUpdateDto
import com.runningcoach.data.WorkoutUpdateDto
import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable

/** A move's PUT of the owner's library workout [workoutId]: the fields it sends and the ones it replaces. */
@Serializable
data class PendingWorkoutPut(
    val workoutId: Long,
    val after: WorkoutUpdateDto,
    val before: WorkoutUpdateDto,
)

/** A move's PUT of the athlete's calendar event [eventId], plan slot [slotId]'s, moving between [from] and [to]. */
@Serializable
data class PendingEventPut(
    val eventId: Long,
    val slotId: Long,
    val from: LocalDate,
    val to: LocalDate,
    val after: EventUpdateDto,
    val before: EventUpdateDto,
)

/** A plan record's moved workouts and accepted deviations, before a move and as the move records them. */
@Serializable
data class MoveBookkeeping(
    val movedWorkouts: Map<Long, String>,
    val acceptedDeviations: List<AcceptedDeviationRecord>,
)

/**
 * A browser move or swap whose requests may still be executing upstream. It reserves the plan [slots] from before the
 * first read; once the writes are known it is expanded with them, before any is sent. Without [workoutPuts] nothing
 * was sent.
 */
@Serializable
data class PendingMove(
    val id: String,
    val athleteId: String,
    val ownerId: String,
    val folderId: Long,
    val sourceWorkoutId: Long,
    val destination: LocalDate,
    val slots: List<Long>,
    val swap: Boolean = false,
    val workoutPuts: List<PendingWorkoutPut> = emptyList(),
    val eventPuts: List<PendingEventPut> = emptyList(),
    val recordBefore: MoveBookkeeping? = null,
    val recordAfter: MoveBookkeeping? = null,
) {
    /** Whether a write may have been sent. */
    val sending: Boolean get() = workoutPuts.isNotEmpty()
}

/** Persists a move before its first request and keeps it until its outcome is established. */
interface MoveRecovery {
    /** [athleteId]'s pending moves, or every athlete's when null. */
    suspend fun pending(athleteId: String? = null): List<PendingMove>

    /** Reserves [slots] of folder [folderId]; null when an unresolved operation conflicts. */
    suspend fun begin(
        athleteId: String,
        ownerId: String,
        folderId: Long,
        sourceWorkoutId: Long,
        destination: LocalDate,
        slots: List<Long>,
    ): PendingMove?

    /** Records [next], the same move with its writes and events, before the first is sent; null when refused. */
    suspend fun expand(
        pending: PendingMove,
        next: PendingMove,
    ): PendingMove?

    suspend fun finish(pending: PendingMove): Boolean

    suspend fun <T> withPending(
        pending: PendingMove,
        block: suspend () -> T,
    ): T
}

/** Browser safety history for a move or deletion is unavailable, invalid or held by an earlier write. */
class CalendarEditRecoveryException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

internal expect fun defaultMoveRecovery(): MoveRecovery?

/** What settling a pending browser move or deletion found. */
sealed interface PendingEditResult {
    /** It landed; it is recorded and released. */
    data object Settled : PendingEditResult

    /** Nothing had been sent; it is released. */
    data object Released : PendingEditResult

    /** Its outcome is not established, so pending operation [id] stays: check intervals.icu and confirm it. */
    data class Unresolved(
        val message: String,
        val id: String,
    ) : PendingEditResult

    /** Released after the user checked intervals.icu; [message] says what was found. */
    data class Checked(
        val message: String,
    ) : PendingEditResult

    /** It could not be read or released, and stays pending. */
    data class Failure(
        val message: String,
    ) : PendingEditResult

    data object NotPending : PendingEditResult

    data object Busy : PendingEditResult
}

/** Pending browser moves or deletions as listed, or why they could not be read. */
sealed interface PendingEdits<out T> {
    data class Listed<T>(
        val pending: List<T>,
    ) : PendingEdits<T>

    data class Failure(
        val message: String,
    ) : PendingEdits<Nothing>
}

/** Shown while a move or deletion may still arrive. */
const val PENDING_CALENDAR_EDIT =
    "An earlier change may still arrive. Check intervals.icu and reconcile it before retrying."

/** Shown when the user releases a pending move or deletion after checking intervals.icu. */
const val CHECKED_CALENDAR_EDIT = "The earlier request could still arrive later; check intervals.icu again if the calendar changes."

/**
 * [block], a preferences update; with [retry], as in a browser, tried again when it fails, as an unrelated save can move
 * the browser record on between its read and its write. Each such update is idempotent.
 */
internal suspend fun <T> retryingUpdate(
    retry: Boolean,
    block: suspend () -> T,
): T {
    if (retry) {
        repeat(PREFERENCE_UPDATE_ATTEMPTS - 1) {
            try {
                return block()
            } catch (e: PreferencesException) {
                // Tried again below.
            }
        }
    }
    return block()
}

private const val PREFERENCE_UPDATE_ATTEMPTS = 3
