package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.PreferencesException
import com.runningcoach.data.IntervalsApiException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Runs one load at a time in [scope]: a new load cancels the one in progress; [setStatus] tracks loading and the error
 * an intervals.icu, preferences-file or other [LoadException] failure reports.
 */
internal class LoadRunner(
    private val scope: CoroutineScope,
    private val setStatus: (loading: Boolean, error: String?) -> Unit,
) {
    private var current: Job? = null

    fun launch(load: suspend () -> Unit): Job {
        current?.cancel()
        return scope
            .launch {
                setStatus(true, null)
                try {
                    load()
                    setStatus(false, null)
                } catch (e: IntervalsApiException) {
                    setStatus(false, e.message)
                } catch (e: LoadException) {
                    setStatus(false, e.message)
                } catch (e: PreferencesException) {
                    setStatus(false, e.message)
                }
            }.also { current = it }
    }

    /** Cancels the load in progress, if any, leaving the status as it was. */
    fun cancel() {
        current?.cancel()
    }
}

/** A load step that failed outside intervals.icu; [message] is shown to the user. */
internal class LoadException(
    message: String,
    cause: Throwable,
) : Exception(message, cause)

/** Calls [action] for every athlete selected after now; the current athlete is the caller's to load. */
internal fun AthleteSession.onAthleteChange(
    scope: CoroutineScope,
    action: () -> Unit,
): Job = scope.launch { selectedAthleteId.drop(1).collect { action() } }

/** A job that has already completed: what an action that has nothing to do returns. */
internal fun completedJob(): Job = Job().apply { complete() }
