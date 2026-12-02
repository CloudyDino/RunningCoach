package com.runningcoach.app

import com.runningcoach.data.IntervalsApiException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** One object a write created or changed in intervals.icu; [type] is `folder`, `workout` or `training-plan`. */
data class WrittenObject(
    val type: String,
    val id: String,
) {
    companion object {
        const val FOLDER = "folder"
        const val WORKOUT = "workout"
        const val TRAINING_PLAN = "training-plan"
    }
}

/** The outcome of [WriteCoordinator.runExclusive]: the block's value, or [Busy] when it did not run. */
sealed interface Exclusive<out T> {
    data class Ran<T>(
        val value: T,
    ) : Exclusive<T>

    /** Another write for the same athlete was already in flight. */
    data object Busy : Exclusive<Nothing>
}

/** Allows at most one write sequence, including its read-back verification, per athlete at a time. */
class WriteCoordinator {
    private val running = MutableStateFlow<Set<String>>(emptySet())

    /** The athlete ids with a write sequence in progress. */
    val inFlight: StateFlow<Set<String>> = running.asStateFlow()

    /** Runs [block] unless a write for [athleteId] is already in flight, in which case it returns [Exclusive.Busy] at once. */
    suspend fun <T> runExclusive(
        athleteId: String,
        block: suspend () -> T,
    ): Exclusive<T> {
        while (true) {
            val current = running.value
            if (athleteId in current) return Exclusive.Busy
            if (running.compareAndSet(current, current + athleteId)) break
        }
        try {
            return Exclusive.Ran(block())
        } finally {
            running.update { it - athleteId }
        }
    }
}

/**
 * Whether the request reached intervals.icu and succeeded although its body was unreadable: the client reports that
 * as an exception with the 2xx status, so the write most likely landed.
 */
internal val IntervalsApiException.answeredSuccess: Boolean get() = status != null && status in SUCCESS_STATUSES

/** Whether the write may have landed: it answered 2xx, failed in transport, or answered a server error. */
internal val IntervalsApiException.mayHaveLanded: Boolean
    get() = answeredSuccess || status == null || status >= FIRST_SERVER_ERROR

private val SUCCESS_STATUSES = 200..299
private const val FIRST_SERVER_ERROR = 500
