package com.runningcoach.ui

import com.runningcoach.app.AnalysisContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The analysis the web Dashboard's suggestions card and the sidebar's count show, and whose athlete it is. */
internal data class WebSuggestionsSummaryState(
    val athleteId: String? = null,
    val suggestions: SuggestionsState = SuggestionsState(),
)

/**
 * The web counterpart of what the desktop's suggestions holder gives the Dashboard, the sidebar and the athlete switcher:
 * the selected athlete's analysis, run with GET requests only as each athlete is selected and after a change made here
 * ([load]), or taken from the Suggestions page's newer one ([show]); and each analysed athlete's writable suggestions,
 * kept across switches, which flag that athlete (SPEC AC 101, 102). One analysis runs at a time: a new load, or the
 * page's newer analysis of the same athlete, cancels the one in progress, as switching athletes does on the desktop.
 */
internal class WebSuggestionsSummary(
    private val scope: CoroutineScope,
    private val analyse: suspend (athleteId: String) -> AnalysisContext,
    private val errorText: (Exception) -> String,
) {
    private val mutable = MutableStateFlow(WebSuggestionsSummaryState())
    val state: StateFlow<WebSuggestionsSummaryState> = mutable.asStateFlow()
    private val writable = MutableStateFlow<Map<String, Int>>(emptyMap())

    /** Each analysed athlete's writable suggestions in their last analysis. */
    val pendingWritable: StateFlow<Map<String, Int>> = writable.asStateFlow()
    private var generation = 0L
    private var running: Job? = null

    fun load(athleteId: String): Job {
        running?.cancel()
        val current = ++generation
        mutable.update {
            WebSuggestionsSummaryState(
                athleteId,
                SuggestionsState(loading = true, context = it.suggestions.context.takeIf { _ -> it.athleteId == athleteId }),
            )
        }
        return scope
            .launch {
                try {
                    val context = analyse(athleteId)
                    if (current == generation) present(athleteId, context)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (current == generation) {
                        mutable.value = WebSuggestionsSummaryState(athleteId, SuggestionsState(error = errorText(e)))
                    }
                }
            }.also { running = it }
    }

    /** Shows [context], the selected [athleteId]'s analysis from the Suggestions page, in place of any load still running. */
    fun show(
        athleteId: String,
        context: AnalysisContext,
    ) {
        running?.cancel()
        generation++
        present(athleteId, context)
    }

    private fun present(
        athleteId: String,
        context: AnalysisContext,
    ) {
        mutable.value = WebSuggestionsSummaryState(athleteId, SuggestionsState(context = context))
        writable.update { it + (athleteId to actionableCount(context.suggestions)) }
    }

    /** Forgets the athletes no longer listed. */
    fun keep(athleteIds: List<String>) = writable.update { it.filterKeys { id -> id in athleteIds } }
}
