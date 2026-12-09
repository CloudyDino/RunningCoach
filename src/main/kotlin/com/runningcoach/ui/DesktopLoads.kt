package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.data.IntervalsApiException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/** A [LoadRunner] whose intervals.icu failures read as [session]'s loads say them. */
internal fun LoadRunner(
    scope: CoroutineScope,
    session: AthleteSession,
    setStatus: (loading: Boolean, error: String?) -> Unit,
): LoadRunner = LoadRunner(scope, { loadErrorText(it, session) }, session.services.logger, setStatus)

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
