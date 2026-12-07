package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.PreferencesException
import com.runningcoach.data.IntervalsApiException
import io.ktor.http.encodeURLPathPart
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
): String {
    val status = e.status ?: return "intervals.icu could not be reached. Check your connection, then refresh to try again."
    val athlete =
        session?.athleteIds?.drop(1)?.firstOrNull {
            val path = "/athlete/${it.encodeURLPathPart()}"
            e.path == path || e.path.startsWith("$path/")
        }
    return when {
        session?.client?.oauth == true && status == HTTP_UNAUTHORIZED ->
            OAUTH_SIGN_IN_EXPIRED
        session?.client?.oauth == true && status == HTTP_FORBIDDEN && athlete != null ->
            "${session.athleteName(athlete)} hasn't allowed apps used by their coach to see their data. " +
                "They can turn it on in intervals.icu Settings → Apps."
        session?.client?.oauth == true && status == HTTP_FORBIDDEN ->
            "intervals.icu refused this request (HTTP 403). Check your sign-in permissions in intervals.icu Settings → Apps."
        status == HTTP_UNAUTHORIZED || status == HTTP_FORBIDDEN ->
            "intervals.icu refused the API key (HTTP $status). Check it in Settings, then refresh."
        status == HTTP_TOO_MANY_REQUESTS -> "intervals.icu is busy (HTTP $status). Wait a moment, then refresh."
        status >= HTTP_SERVER_ERROR -> "intervals.icu had a problem answering (HTTP $status). Refresh to try again."
        else -> "intervals.icu could not answer this request (HTTP $status). Refresh to try again."
    }
}

private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_SERVER_ERROR = 500
internal const val OAUTH_SIGN_IN_EXPIRED = "Your sign-in expired or was revoked. Disconnect in Settings → Account, then sign in again."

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
