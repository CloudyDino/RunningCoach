package com.runningcoach.app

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

/** A write gate also exposes its lifecycle to logout and the UI. */
interface WriteAccess {
    val inFlight: StateFlow<Set<String>>
    val finishedWrites: StateFlow<Long>

    suspend fun <T> runOrBusy(
        athleteId: String,
        busy: T,
        block: suspend () -> T,
    ): T

    fun close(): Boolean

    fun reopen()
}

/**
 * Allows at most one write sequence, including its read-back verification, per athlete at a time. Once [close]d, for
 * example while the session logs out, it starts no write at all. Browser callers must also acquire cross-tab locks.
 */
class WriteCoordinator : WriteAccess {
    private val running = MutableStateFlow<Set<String>>(emptySet())
    private val lock = CoordinatorLock()
    private var closed = false

    /** The athlete ids with a write sequence in progress. */
    override val inFlight: StateFlow<Set<String>> = running.asStateFlow()

    private val finished = MutableStateFlow(0L)

    /** How many write sequences have finished, whatever their outcome; it changes after every one that ran. */
    override val finishedWrites: StateFlow<Long> = finished.asStateFlow()

    override suspend fun <T> runOrBusy(
        athleteId: String,
        busy: T,
        block: suspend () -> T,
    ): T {
        val acquired =
            lock.withLock {
                if (closed || athleteId in running.value) {
                    false
                } else {
                    running.update { it + athleteId }
                    true
                }
            }
        if (!acquired) return busy
        try {
            return block()
        } finally {
            lock.withLock { running.update { it - athleteId } }
            finished.update { it + 1 }
        }
    }

    /** Refuses every later write and returns true; returns false, staying open, while any write is in flight. */
    override fun close(): Boolean =
        lock.withLock {
            if (running.value.isNotEmpty()) {
                false
            } else {
                closed = true
                true
            }
        }

    /** Allows writes again after [close], for a logout that did not go ahead. */
    override fun reopen() = lock.withLock { closed = false }
}

internal expect class CoordinatorLock() {
    fun <T> withLock(block: () -> T): T
}
