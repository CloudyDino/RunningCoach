package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.PreferencesException
import com.runningcoach.data.IntervalsApiException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * Runs one load at a time in [scope]: a new load cancels the one in progress; [setStatus] tracks loading and the error
 * an intervals.icu, preferences-file or other [LoadException] failure reports. Only the current load reports, so a load
 * superseded meanwhile, the original of a follow-up load it started itself included, never clears its successor's status.
 */
internal class LoadRunner(
    private val scope: CoroutineScope,
    private val session: AthleteSession,
    private val setStatus: (loading: Boolean, error: String?) -> Unit,
) {
    @Volatile
    private var current: Job? = null

    fun launch(load: suspend () -> Unit): Job {
        current?.cancel()
        // Started once it is current, so even a load that runs at once reports as the current one.
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val self = coroutineContext.job
                val report = { loading: Boolean, error: String? -> if (current === self) setStatus(loading, error) }
                report(true, null)
                try {
                    load()
                    report(false, null)
                } catch (e: IntervalsApiException) {
                    report(false, loadErrorText(e, session))
                } catch (e: LoadException) {
                    report(false, e.message)
                } catch (e: PreferencesException) {
                    report(false, e.message)
                }
            }
        current = job
        job.start()
        return job
    }

    /** Cancels the load in progress, if any, leaving the status as it was. */
    fun cancel() {
        current?.cancel()
    }
}

/**
 * What a load that [e] stopped says (QA-17): what went wrong in plain words, its HTTP status when there was one, and
 * what to do, never the request line ("GET /athlete/… failed after 5 attempts").
 */
internal fun loadErrorText(
    e: IntervalsApiException,
    session: AthleteSession? = null,
): String = readLoadErrorText(e, session?.client?.oauth == true, session?.athleteIds?.drop(1).orEmpty(), session?.athleteName ?: { it })

/** Calls [action] for every athlete selected after now; the current athlete is the caller's to load. */
internal fun AthleteSession.onAthleteChange(
    scope: CoroutineScope,
    action: () -> Unit,
): Job = scope.launch { selectedAthleteId.drop(1).collect { action() } }
