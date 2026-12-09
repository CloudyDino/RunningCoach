package com.runningcoach.ui

import com.runningcoach.app.PreferencesException
import com.runningcoach.data.IntervalsApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

/**
 * Runs one load at a time in [scope]: a new load cancels the one in progress; [setStatus] tracks loading and the error
 * an intervals.icu, preferences-file or other [LoadException] failure reports. Only the current load reports, so a load
 * superseded meanwhile, the original of a follow-up load it started itself included, never clears its successor's status.
 */
internal open class PortableLoadRunner(
    private val scope: CoroutineScope,
    private val errorText: (IntervalsApiException) -> String,
    private val log: (String) -> Unit = {},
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
                    report(false, errorText(e))
                } catch (e: LoadException) {
                    report(false, e.message)
                } catch (e: PreferencesException) {
                    report(false, e.message)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Whatever else stopped it (data that can't be read, say), the page leaves loading and says so; the
                    // log names the failure's kind alone, never data it may hold.
                    log("Load failed: ${e::class.simpleName}")
                    report(false, LOAD_FAILED)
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

/** What a load stopped by anything but intervals.icu or stored data says. */
internal const val LOAD_FAILED = "Couldn't load this page. Check your connection and try Refresh."
