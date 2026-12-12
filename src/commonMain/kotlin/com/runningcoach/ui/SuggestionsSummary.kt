package com.runningcoach.ui

import com.runningcoach.app.AnalysisContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The analysis the sidebar's count, the athlete switcher's flags and the web Dashboard's card show, and whose athlete it is. */
internal data class SuggestionsSummaryState(
    val athleteId: String? = null,
    val suggestions: SuggestionsState = SuggestionsState(),
)

/**
 * What the sidebar's count and the athlete switcher's flags show on every platform, and the web Dashboard's card: the
 * selected athlete's last finished analysis, kept while the next one runs, so the count never drops to 0 meanwhile. A
 * platform runs it with GET requests only ([load]), or gives it the Suggestions page's newer one ([show]), as the
 * desktop does for every analysis it finishes; and each analysed athlete's writable suggestions,
 * kept across switches, which flag that athlete (SPEC AC 101, 102). One analysis runs at a time: a new load, or the
 * page's newer analysis of the same athlete, cancels the one in progress, as switching athletes does on the desktop.
 */
internal class SuggestionsSummary(
    private val scope: CoroutineScope,
    private val analyse: suspend (athleteId: String) -> AnalysisContext,
    private val errorText: (Exception) -> String,
) {
    private val mutable = MutableStateFlow(SuggestionsSummaryState())
    val state: StateFlow<SuggestionsSummaryState> = mutable.asStateFlow()
    private val writable = MutableStateFlow<Map<String, Int>>(emptyMap())

    /** Each analysed athlete's writable suggestions in their last analysis. */
    val pendingWritable: StateFlow<Map<String, Int>> = writable.asStateFlow()
    private var generation = 0L
    private var running: Job? = null

    fun load(athleteId: String): Job {
        running?.cancel()
        val current = ++generation
        mutable.update {
            SuggestionsSummaryState(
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
                        mutable.value = SuggestionsSummaryState(athleteId, SuggestionsState(error = errorText(e)))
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

    /**
     * Mirrors [page], the Suggestions page's analysis of [athleteId], in place of any load still running: one running keeps
     * the last finished analysis of that athlete, so the count never drops to 0 meanwhile; one finished is shown, with any
     * error the page shows beside it (a write that failed leaves the analysis standing); one that failed with none says so.
     */
    fun follow(
        athleteId: String,
        page: SuggestionsState,
    ) {
        val context = page.context
        when {
            page.loading -> {
                running?.cancel()
                generation++
                mutable.update {
                    SuggestionsSummaryState(
                        athleteId,
                        SuggestionsState(loading = true, context = it.suggestions.context.takeIf { _ -> it.athleteId == athleteId }),
                    )
                }
            }
            context != null -> {
                running?.cancel()
                generation++
                present(athleteId, context, page.error)
            }
            page.error != null -> {
                running?.cancel()
                generation++
                mutable.value = SuggestionsSummaryState(athleteId, SuggestionsState(error = page.error))
            }
        }
    }

    /** Mirrors every state of a Suggestions page ([follow]) as the analysis of the athlete it is of. */
    suspend fun follow(page: Flow<SuggestionsState>) = page.collect { state -> state.athleteId?.let { follow(it, state) } }

    private fun present(
        athleteId: String,
        context: AnalysisContext,
        error: String? = null,
    ) {
        mutable.value = SuggestionsSummaryState(athleteId, SuggestionsState(context = context, error = error))
        // Beside an error (an analysis or an Accept that failed), the page may hold the analysis without its suggestions:
        // the athlete's flag keeps the last count until an analysis succeeds.
        if (error == null) writable.update { it + (athleteId to actionableCount(context.suggestions)) }
    }

    /** Forgets the athletes no longer listed. */
    fun keep(athleteIds: List<String>) = writable.update { it.filterKeys { id -> id in athleteIds } }
}

internal suspend fun followSuggestionsSummary(
    summary: SuggestionsSummary,
    holder: SuggestionsHolder,
) = summary.follow(holder.state)
