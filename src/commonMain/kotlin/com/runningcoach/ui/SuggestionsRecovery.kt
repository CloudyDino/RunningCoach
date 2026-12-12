package com.runningcoach.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The session's unfinished suggestion writes: each list read again when Suggestions opens and after every write. */
internal interface SuggestionsRecovery {
    /** Whether a check or release is running, which holds every control of the session (Q1). */
    val busy: StateFlow<Boolean>

    /** Reads every unfinished list again, settling what a read can prove arrived; nothing is sent. */
    suspend fun refresh()
}

/** The recoveries of a device that restores on failure: nothing to check, release or hold the session for. */
internal object NoSuggestionsRecovery : SuggestionsRecovery {
    override val busy: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()

    override suspend fun refresh() = Unit
}
