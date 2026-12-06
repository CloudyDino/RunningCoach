package com.runningcoach.app

import com.runningcoach.data.IntervalsApiException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** One object a write created or changed in intervals.icu; [type] is `folder`, `workout`, `event` or `sport-settings`. */
data class WrittenObject(
    val type: String,
    val id: String,
) {
    companion object {
        const val FOLDER = "folder"
        const val WORKOUT = "workout"
        const val EVENT = "event"
        const val SPORT_SETTINGS = "sport-settings"
    }
}

/**
 * Allows at most one write sequence, including its read-back verification, per athlete at a time. Once [close]d, for
 * example while the session logs out, it starts no write at all.
 */
class WriteCoordinator {
    private val running = MutableStateFlow<Set<String>>(emptySet())
    private val lock = Any()
    private var closed = false

    /** The athlete ids with a write sequence in progress. */
    val inFlight: StateFlow<Set<String>> = running.asStateFlow()

    private val finished = MutableStateFlow(0L)

    /** How many write sequences have finished, whatever their outcome; it changes after every one that ran. */
    val finishedWrites: StateFlow<Long> = finished.asStateFlow()

    /**
     * Runs [block] and returns its value, unless a write for [athleteId] is already in flight or the coordinator is
     * closed: then it returns [busy] at once, without running [block].
     */
    suspend fun <T> runOrBusy(
        athleteId: String,
        busy: T,
        block: suspend () -> T,
    ): T {
        synchronized(lock) {
            if (closed || athleteId in running.value) return busy
            running.update { it + athleteId }
        }
        try {
            return block()
        } finally {
            synchronized(lock) { running.update { it - athleteId } }
            finished.update { it + 1 }
        }
    }

    /** Refuses every later write and returns true; returns false, staying open, while any write is in flight. */
    fun close(): Boolean =
        synchronized(lock) {
            if (running.value.isNotEmpty()) return false
            closed = true
            true
        }

    /** Allows writes again after [close], for a logout that did not go ahead. */
    fun reopen() = synchronized(lock) { closed = false }
}

/**
 * Whether the request reached intervals.icu and succeeded although its body was unreadable: the client reports that
 * as an exception with the 2xx status, so the write most likely landed.
 */
internal val IntervalsApiException.answeredSuccess: Boolean get() = status != null && status in SUCCESS_STATUSES

/** Whether the write may have landed: it answered 2xx, failed in transport, or answered a server error. */
internal val IntervalsApiException.mayHaveLanded: Boolean
    get() = answeredSuccess || status == null || status >= FIRST_SERVER_ERROR

/** [block]'s value, or null when its request failed. */
internal suspend fun <T> runCatchingApi(block: suspend () -> T): T? =
    try {
        block()
    } catch (e: IntervalsApiException) {
        null
    }

/**
 * [call] failed with [e] after [written]: [target] counts as written when the call answered 2xx, and as uncertain
 * when it may have reached the server before failing.
 */
internal fun writeFailure(
    call: String,
    written: List<WrittenObject>,
    target: WrittenObject,
    e: IntervalsApiException,
): AcceptResult.Failure =
    when {
        e.answeredSuccess -> AcceptResult.Failure(call, written + target, "$call failed (${e.message}).")
        e.mayHaveLanded ->
            AcceptResult.Failure(call, written, "$call failed (${e.message}); it may still have been applied.", listOf(target))
        else -> AcceptResult.Failure(call, written, "$call failed (${e.message}).")
    }

private val SUCCESS_STATUSES = 200..299
private const val FIRST_SERVER_ERROR = 500
