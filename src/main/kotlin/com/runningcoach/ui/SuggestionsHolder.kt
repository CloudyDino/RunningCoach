package com.runningcoach.ui

import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AcceptService
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AthleteSession
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.InjuryReportRecord
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.Suggestion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.time.LocalDate

/**
 * The selected athlete's suggestions: [context] is the last analysis, [result] the last Accept's outcome, [writing]
 * whether a write for the athlete is in flight (AC 101).
 */
data class SuggestionsState(
    val loading: Boolean = false,
    val error: String? = null,
    val context: AnalysisContext? = null,
    val selectedFolderId: Long? = null,
    val result: AcceptResult? = null,
    val writing: Boolean = false,
)

/**
 * Analyses a plan folder for the selected athlete, and again whenever another athlete is selected. Analysis, reject
 * and injury reports only read from intervals.icu (AC 95, 106); only [accept] writes, through [AcceptService].
 */
class SuggestionsHolder(
    private val session: AthleteSession,
    private val analysis: AnalysisService,
    private val accept: AcceptService,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(SuggestionsState())
    val state: StateFlow<SuggestionsState> = mutableState.asStateFlow()
    private val loads = LoadRunner(scope) { loading, error -> mutableState.update { it.copy(loading = loading, error = error) } }

    init {
        scope.launch {
            combine(session.writes.inFlight, session.selectedAthleteId) { ids, id -> id in ids }
                .collect { writing -> mutableState.update { it.copy(writing = writing) } }
        }
        session.onAthleteChange(scope) {
            // Never show the previous athlete's suggestions or result; the new athlete starts on its applied plan.
            mutableState.update { SuggestionsState(writing = it.writing) }
            analyse()
        }
    }

    /** Analyses the selected folder, by default the applied plan, dropping any analysis in progress. */
    fun analyse(): Job = analyseWith(methodOverride = null)

    /** Analyses folder [id] instead. */
    fun selectFolder(id: Long): Job {
        mutableState.update { it.copy(selectedFolderId = id, result = null) }
        return analyse()
    }

    /** Records [id] as the selected folder's method when none is recorded, then analyses it again (AC 63). */
    fun chooseMethod(id: MethodId): Job = analyseWith(methodOverride = id)

    /**
     * Stores [vdot] as the anchor the analysed folder's paces were written from, so its zones (and so its edits) can
     * be trusted, then analyses it again. Does nothing while no folder is analysed.
     */
    fun chooseAnchor(vdot: Double): Job {
        val folderId = state.value.context?.folderId ?: return Job().apply { complete() }
        return scope.launch {
            val failure =
                try {
                    withContext(session.services.ioDispatcher) { session.services.planAnchors.store(folderId, vdot) }
                    analyse().join()
                    return@launch
                } catch (e: IOException) {
                    e
                } catch (e: SerializationException) {
                    e
                }
            mutableState.update { it.copy(error = "Could not store the plan's anchor: ${failure.message}") }
        }
    }

    /** Stores [s]'s fingerprint for the selected athlete, so later analyses omit it (AC 96), and drops it from the list. */
    fun reject(s: Suggestion): Job {
        val athleteId = session.selectedAthleteId.value
        return scope.launch {
            if (!updateSettings(athleteId) { it.copy(rejectedFingerprints = it.rejectedFingerprints + s.fingerprint) }) return@launch
            if (athleteId != session.selectedAthleteId.value) return@launch
            mutableState.update { st ->
                st.copy(context = st.context?.let { c -> c.copy(suggestions = c.suggestions.filter { it.fingerprint != s.fingerprint }) })
            }
        }
    }

    /**
     * Writes [s] back to its workout and shows the result, then analyses again after anything that may have written or
     * a refusal because the plan changed. Does nothing while a write for the selected athlete is in flight; a result
     * for an athlete no longer selected is not shown. A thrown failure drops the listed edits until the next analysis.
     */
    fun accept(s: Suggestion): Job {
        if (state.value.writing) return Job().apply { complete() }
        val athleteId = session.selectedAthleteId.value
        val ctx = state.value.context?.accept
        mutableState.update { it.copy(error = null, result = null) }
        return scope.launch {
            val failure =
                try {
                    val result = if (ctx == null) AcceptResult.NotWritable(METHOD_UNKNOWN_REASON) else accept.accept(s, ctx, athleteId)
                    if (athleteId != session.selectedAthleteId.value) return@launch
                    mutableState.update { it.copy(result = result) }
                    // The listed edits were built from the workout as analysed. After anything that may have written,
                    // even a failed PUT, or a stale refusal, they are no longer safe to leave actionable.
                    val refresh =
                        when (result) {
                            is AcceptResult.Success, is AcceptResult.VerificationFailed, is AcceptResult.Failure -> true
                            AcceptResult.Stale -> true
                            is AcceptResult.NotWritable, AcceptResult.Busy -> false
                        }
                    if (refresh) analyse().join()
                    return@launch
                } catch (e: IntervalsApiException) {
                    e
                } catch (e: IOException) {
                    e
                } catch (e: SerializationException) {
                    e
                }
            if (athleteId != session.selectedAthleteId.value) return@launch
            // What was written is unknown.
            mutableState.update { it.withoutActions().copy(error = "Accepting stopped: ${failure.message}. $CHECK_INTERVALS_MESSAGE") }
        }
    }

    /** Stores an injury report for the selected athlete starting [startDate]; while active only rule 8 applies (AC 31). */
    fun reportInjury(
        startDate: LocalDate,
        note: String,
    ): Job = updateThenAnalyse { it.copy(injuryReports = it.injuryReports + InjuryReportRecord(startDate.toString(), note)) }

    /** Marks every active injury report of the selected athlete resolved [on], so the other rules apply again (AC 68). */
    fun resolveInjury(on: LocalDate): Job =
        updateThenAnalyse { s ->
            s.copy(injuryReports = s.injuryReports.map { if (it.resolvedOn == null) it.copy(resolvedOn = on.toString()) else it })
        }

    private fun analyseWith(methodOverride: MethodId?): Job =
        loads.launch {
            // Until this analysis succeeds, the previous one's cards belong to another folder or to the plan before a write.
            mutableState.update { it.withoutActions() }
            val context = prefsOrLoadException { analysis.analyse(state.value.selectedFolderId, methodOverride) }
            mutableState.update { it.copy(context = context, selectedFolderId = context.folderId) }
        }

    private fun updateThenAnalyse(transform: (AthleteSettings) -> AthleteSettings): Job {
        val athleteId = session.selectedAthleteId.value
        return scope.launch {
            if (updateSettings(athleteId, transform) && athleteId == session.selectedAthleteId.value) analyse().join()
        }
    }

    /** Stores [transform] of [athleteId]'s settings; false after reporting why the preferences file could not be written. */
    private suspend fun updateSettings(
        athleteId: String,
        transform: (AthleteSettings) -> AthleteSettings,
    ): Boolean {
        val failure =
            try {
                withContext(session.services.ioDispatcher) {
                    session.services.prefs.update { p ->
                        p.copy(athletes = p.athletes + (athleteId to transform(p.athletes[athleteId] ?: AthleteSettings())))
                    }
                }
                return true
            } catch (e: IOException) {
                e
            } catch (e: SerializationException) {
                e
            }
        mutableState.update { it.copy(error = "Could not use the preferences file: ${failure.message}") }
        return false
    }

    /** Runs [block], turning a preferences-file failure into a [LoadException] the load reports. */
    private suspend fun <T> prefsOrLoadException(block: suspend () -> T): T =
        try {
            block()
        } catch (e: IOException) {
            throw LoadException("Could not read the preferences file: ${e.message}", e)
        } catch (e: SerializationException) {
            throw LoadException("Could not read the preferences file: ${e.message}", e)
        }

    /**
     * This state with the listed suggestions and accept context dropped: they were built from inputs that may no longer
     * hold, so they must not stay actionable until an analysis succeeds.
     */
    private fun SuggestionsState.withoutActions() = copy(context = context?.copy(suggestions = emptyList(), accept = null))

    companion object {
        /** [AcceptResult.NotWritable.reason] while the analysed plan's method is unknown (AC 63). */
        const val METHOD_UNKNOWN_REASON = "choose the plan's training method before accepting"

        private const val CHECK_INTERVALS_MESSAGE = "Check intervals.icu for the workout and the applied plan."
    }
}
