package com.runningcoach.ui

import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AcceptService
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.CreateResult
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.PlanDetailsWriteResult
import com.runningcoach.app.PlanDetailsWriter
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.RevisionService
import com.runningcoach.app.ThresholdWriter
import com.runningcoach.app.prefsIo
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.InjuryReportRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate

/** An Away card, [suggestion], to write from [ctx]'s analysis. */
private class Revision(
    val suggestion: Suggestion,
    val ctx: AcceptContext,
)

/**
 * Analyses a plan folder for the selected athlete, and again whenever another athlete is selected. Analysis, reject,
 * injury reports and goals are stored locally; goal edits also synchronize shared plan details. [accept] writes through
 * [AcceptService], except for a goal card, and an Away card, which [RevisionService] writes, and
 * [confirmThreshold], through [ThresholdWriter].
 */
class SuggestionsHolder(
    private val session: AthleteSession,
    private val analysis: AnalysisService,
    private val accept: AcceptService,
    private val scope: CoroutineScope,
    private val threshold: ThresholdWriter,
    private val revisions: RevisionService,
) {
    private val mutableState = MutableStateFlow(SuggestionsState(athleteId = session.selectedAthleteId.value))
    val state: StateFlow<SuggestionsState> = mutableState.asStateFlow()
    private val loads = LoadRunner(scope, session) { loading, error -> mutableState.update { it.copy(loading = loading, error = error) } }
    private val writable = MutableStateFlow<Map<String, Int>>(emptyMap())

    // An Away card's revised plan, written in the place of what its card shows it replaces (SPEC AC 69).
    private val revisionWrite =
        ReplaceWrite<Revision>(
            scope,
            session,
            { r, athleteId, token -> revisions.acceptAway(r.suggestion, r.ctx, athleteId, token) },
            {},
            ::showRevision,
            { athleteId, failure -> stopped(athleteId, failure, CHECK_INTERVALS_MESSAGE) },
            { mutableState.update { it.copy(error = null, result = null, revision = null) } },
            // Not stale: a stopped revision's error stays shown; a returned result is analysed again by [showRevision].
            onApplied = { athleteId, folderId -> followApplied(athleteId, folderId, markStale = false) },
            onReread = { athleteId, read ->
                mutableState.update { current ->
                    if (athleteId == session.selectedAthleteId.value && read.token.planId == current.context?.accept?.folderId) {
                        current.copy(replace = ReplaceRead(athleteId, read, changed = true))
                    } else {
                        current
                    }
                }
            },
        )

    // Bumped by [followApplied], so an analysis that began before it never puts back the folder it read.
    @Volatile
    private var appliedWrites = 0L

    // The folder the user chose with [selectFolder] since the analysis last followed the applied plan, if any (RR-1).
    private var picked: Long? = null
    private var goalEditGeneration = 0L

    /** Each analysed athlete's writable suggestions in their last analysis, kept across athlete switches (SPEC AC 102). */
    val pendingWritable: StateFlow<Map<String, Int>> = writable.asStateFlow()

    init {
        scope.launch { session.writingFlow().collect { writing -> mutableState.update { it.copy(writing = writing) } } }
        session.onAthleteChange(scope) {
            // Never show the previous athlete's suggestions or result; the new athlete starts on its applied plan.
            mutableState.update { SuggestionsState(athleteId = session.selectedAthleteId.value, writing = it.writing) }
            picked = null
            revisionWrite.clear()
            analyse()
        }
    }

    /** Analyses the selected folder, by default the applied plan, dropping any analysis in progress. */
    fun analyse(): Job = analyseWith(methodOverride = null)

    /**
     * Marks the analysis out of date after its inputs changed on another tab (an away period saved or deleted, a plan
     * written, a move saved), so a screen showing it analyses again at once, and one shown later when it opens
     * ([analyseIfStale]).
     */
    fun markStale() = mutableState.update { it.copy(stale = true) }

    /**
     * After an applying plan write for [athleteId] (the plan builder's or a Realign write, [appliedBy]): the analysis is
     * out of date, and the next one reads [folderId], the plan the write applied, or, when null, its outcome unknown,
     * whichever plan is applied then, never the folder the last analysis read, which may be the plan it replaced. A folder
     * the user picked that was not the applied plan the last analysis read, so not the plan replaced, stays theirs (RR-1).
     * Nothing for an athlete no longer selected, whose analysis starts on its applied plan when selected again. With
     * [markStale] false the analysis is not marked out of date, for a caller that analyses again itself or must keep an
     * error shown (an Away revision, RR-3).
     */
    fun followApplied(
        athleteId: String,
        folderId: Long?,
        markStale: Boolean = true,
    ) {
        if (athleteId != session.selectedAthleteId.value) return
        val pick = picked
        val applied = state.value.context?.appliedFolderId
        if (pick != null && state.value.context != null && pick != applied) {
            if (markStale) mutableState.update { it.copy(stale = true) }
            return
        }
        picked = null
        appliedWrites++
        mutableState.update { it.copy(selectedFolderId = folderId, stale = it.stale || markStale) }
    }

    /** Analyses again when the analysis is [SuggestionsState.stale]; otherwise does nothing. */
    fun analyseIfStale(): Job = if (state.value.stale) analyse() else completedJob()

    /** Analyses folder [id] instead. */
    fun selectFolder(id: Long): Job {
        picked = id
        mutableState.update { it.copy(selectedFolderId = id, result = null) }
        return analyse()
    }

    /** Records [id] as the selected folder's method when none is recorded, then analyses it again (AC 63). */
    fun chooseMethod(id: MethodId): Job = analyseWith(methodOverride = id)

    /**
     * Stores [s]'s fingerprint for the selected athlete, so later analyses omit it (AC 96), and drops it from the list. A
     * threshold confirmation raised for [s] is dropped at once, so nothing rejected stays ready to write.
     */
    fun reject(s: Suggestion): Job {
        if (state.value.confirming?.write == s.action) cancelThreshold()
        val athleteId = session.selectedAthleteId.value
        return scope.launch {
            val stored =
                try {
                    session.rejectFingerprint(athleteId, s.fingerprint)
                    true
                } catch (e: PreferencesException) {
                    mutableState.update { it.copy(error = e.message) }
                    false
                }
            if (!stored || athleteId != session.selectedAthleteId.value) return@launch
            mutableState.update { st ->
                st.copy(context = st.context?.let { c -> c.copy(suggestions = c.suggestions.filter { it.fingerprint != s.fingerprint }) })
            }
            state.value.context?.let { countWritable(athleteId, it) }
        }
    }

    /**
     * Does what accepting [s] does ([Suggestion.action]) and shows the result. A goal card's update is stored in the
     * plan's record and shared folder details without touching pace bands; a threshold card only asks
     * for confirmation ([confirmThreshold]); an Away card's revised plan is written through [RevisionService] in the place
     * of what its card shows it replaces ([SuggestionsState.replace], SPEC AC 69), nothing while that is unread or was
     * read for another athlete; a calendar workout's edit is written to that calendar event alone
     * ([AcceptService.acceptCalendar]); anything else is written through
     * [AcceptService]. Each write is analysed again after anything that may have written or a Stale refusal. Does nothing
     * while the athlete has a write in flight; a thrown failure drops the listed edits.
     */
    fun accept(s: Suggestion): Job =
        when (val action = s.action) {
            is SuggestionAction.StoreGoal ->
                updateRecord {
                    it.copy(
                        goalTimeSec = action.update.goalSec,
                        goalBeforeLayoff = DtoMapping.goalBeforeLayoffRecord(action.update.from),
                    )
                }
            is SuggestionAction.WriteThreshold -> {
                mutableState.update { it.copy(confirming = PendingThreshold(session.selectedAthleteId.value, action)) }
                completedJob()
            }
            SuggestionAction.WorkoutEdit, null -> acceptEdit(s)
            SuggestionAction.CalendarEdit -> acceptCalendar(s)
            SuggestionAction.TrimWeek -> if (s.calendarWorkout) acceptCalendar(s) else acceptEdit(s)
            is SuggestionAction.ReviseForAway -> {
                val athleteId = session.selectedAthleteId.value
                val ctx = state.value.context?.accept
                val read = state.value.replace?.applying(athleteId)
                if (ctx == null || read == null || state.value.writing) {
                    completedJob()
                } else {
                    revisionWrite.launch(athleteId, Revision(s, ctx), read)
                }
            }
            // A Realign card is accepted on its own card, which [RealignHolder] writes.
            is SuggestionAction.Realign -> completedJob()
        }

    /**
     * Shows [result], the revised plan's write for [athleteId] in the place of what the card's read [replaced] named,
     * then analyses again unless it was Busy.
     */
    private suspend fun showRevision(
        athleteId: String,
        result: CreateResult,
        replaced: ReplaceInfo?,
    ) {
        if (athleteId != session.selectedAthleteId.value) return
        // A written revision is the applied plan now, and the one to analyse.
        val written = (result as? CreateResult.Success)?.folderId
        if (written != null) picked = null
        mutableState.update { it.copy(revision = result, replaced = replaced, selectedFolderId = written ?: it.selectedFolderId) }
        if (result !is CreateResult.Busy) analyse().join()
    }

    private fun acceptEdit(s: Suggestion): Job {
        if (state.value.writing) return completedJob()
        val athleteId = session.selectedAthleteId.value
        val ctx = state.value.context?.accept
        return launchWrite(
            athleteId,
            CHECK_INTERVALS_MESSAGE,
            { if (ctx == null) AcceptResult.NotWritable(METHOD_UNKNOWN_REASON) else accept.accept(s, ctx, athleteId) },
            ::showAccepted,
        )
    }

    /** Writes [s], an edit of a calendar workout that is not part of a plan, as the last analysis read that calendar. */
    private fun acceptCalendar(s: Suggestion): Job {
        if (state.value.writing) return completedJob()
        val athleteId = session.selectedAthleteId.value
        val check = state.value.context?.calendar
        return launchWrite(
            athleteId,
            CHECK_CALENDAR_MESSAGE,
            { if (check == null) AcceptResult.Stale else accept.acceptCalendar(s, check, athleteId) },
            ::showAccepted,
        )
    }

    /** Shows [result]; whether the analysis is out of date after it: after anything that may have written, or a Stale refusal. */
    private fun showAccepted(result: AcceptResult): Boolean {
        mutableState.update { it.copy(result = result) }
        return when (result) {
            is AcceptResult.Success, is AcceptResult.VerificationFailed, is AcceptResult.Failure -> true
            AcceptResult.Stale -> true
            is AcceptResult.NotWritable, AcceptResult.Busy -> false
        }
    }

    /**
     * Runs [write] for [athleteId] and [show]s its result, then analyses again when [show] says the listed edits are out
     * of date; a thrown failure drops the listed edits, with [check] saying what to look at in intervals.icu.
     */
    private fun <R : Any> launchWrite(
        athleteId: String,
        check: String,
        write: suspend () -> R,
        show: (R) -> Boolean,
    ): Job {
        mutableState.update { it.copy(error = null, result = null, revision = null) }
        return scope.launch {
            val result = stoppable({ stopped(athleteId, it, check) }) { write() } ?: return@launch
            if (athleteId != session.selectedAthleteId.value) return@launch
            if (show(result)) analyse().join()
        }
    }

    /** Reports [failure] of a write for [athleteId], after which what was written is unknown, with [check] to look at. */
    private fun stopped(
        athleteId: String,
        failure: Exception,
        check: String,
    ) {
        if (athleteId != session.selectedAthleteId.value) return
        mutableState.update { it.withoutActions().copy(error = "Accepting stopped: ${failure.message}. $check") }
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

    /**
     * Whether the injury date picker offers [date]: not after today (SPEC AC 97) and, when the analysis has an active
     * injury to resolve, not before it began; any date before an analysis has run.
     */
    fun injuryDateSelectable(date: LocalDate): Boolean {
        val context = state.value.context ?: return true
        val began = context.activeInjury?.startDate
        return date <= context.today && (began == null || date >= began)
    }

    /** Dismisses the threshold confirmation without sending anything. */
    fun cancelThreshold() = mutableState.update { it.copy(confirming = null) }

    /**
     * Writes the confirmed threshold card's T pace to the Run sport settings of the athlete it was analysed for, still
     * selected, through [ThresholdWriter], which refuses a card that is out of date; shows the result, Busy included
     * (SPEC AC 88-92).
     */
    fun confirmThreshold(): Job {
        val pending = state.value.confirming ?: return completedJob()
        mutableState.update { it.copy(confirming = null) }
        if (pending.athleteId != session.selectedAthleteId.value) return completedJob()
        return launchWrite(
            pending.athleteId,
            CHECK_THRESHOLD_MESSAGE,
            { threshold.write(pending.athleteId, pending.write) },
            ::showAccepted,
        )
    }

    /**
     * Stores [seconds] as the analysed plan's goal, replacing any goal a layoff card moved, then analyses again (SPEC
     * AC 83, 86); the plan view offers it whenever the plan has a record.
     */
    fun setGoal(seconds: Int): Job = updateRecord { it.copy(goalTimeSec = seconds, goalBeforeLayoff = null) }

    /**
     * Stores [transform] of the analysed folder's record, then analyses again; a folder without a record gets none, as
     * only the app's own records keep a goal.
     */
    private fun updateRecord(transform: (PlanRecord) -> PlanRecord): Job {
        val key =
            state.value.context
                ?.folderId
                ?.toString() ?: return completedJob()
        val athleteId = session.selectedAthleteId.value
        val generation = ++goalEditGeneration
        return scope.launch {
            val saved =
                try {
                    session.services.prefsIo("use") { prefs ->
                        prefs
                            .update { p ->
                                val record = p.plans[key]
                                if (record != null && record.ownerId == session.ownerId && record.athleteId == athleteId) {
                                    p.copy(plans = p.plans + (key to transform(record)))
                                } else {
                                    p
                                }
                            }.plans[key]
                    }
                } catch (e: PreferencesException) {
                    if (athleteId == session.selectedAthleteId.value) mutableState.update { it.copy(error = e.message) }
                    return@launch
                }
            if (saved != null && (saved.ownerId != session.ownerId || saved.athleteId != athleteId)) {
                if (generation == goalEditGeneration &&
                    athleteId == session.selectedAthleteId.value &&
                    state.value.context
                        ?.folderId
                        ?.toString() == key
                ) {
                    mutableState.update { it.copy(error = GOAL_OTHER_ATHLETE) }
                }
                return@launch
            }
            if (saved != null) {
                val result = PlanDetailsWriter(session, null).updateGoal(saved)
                if (generation == goalEditGeneration && athleteId == session.selectedAthleteId.value) {
                    mutableState.update {
                        it.copy(planDetailsNotice = PLAN_DETAILS_OUTDATED.takeUnless { result == PlanDetailsWriteResult.Verified })
                    }
                }
            }
            if (athleteId == session.selectedAthleteId.value) analyse().join()
        }
    }

    private fun analyseWith(methodOverride: MethodId?): Job {
        // This analysis reads the inputs as they are now, so a change marked before it is covered.
        revisionWrite.clear()
        val selected = session.selectedAthleteId.value
        mutableState.update {
            if (it.athleteId == selected) {
                it.copy(stale = false)
            } else {
                // Run for another athlete selected before the switch reset it: nothing of the last athlete's analysis,
                // its pending confirmation, what its Apply replaces or its picked folder is this one's.
                it.copy(athleteId = selected, context = null, confirming = null, replace = null, selectedFolderId = null, stale = false)
            }
        }
        return loads.launch {
            // Until this analysis succeeds, the previous one's cards belong to another folder or to the plan before a write.
            mutableState.update { it.withoutActions() }
            val athleteId = session.selectedAthleteId.value
            val followed = appliedWrites
            val context = analysis.analyse(state.value.selectedFolderId, methodOverride)
            // What an Away card's Apply replaces is read with the analysis, so the card shows it from the start.
            val ctx = context.accept
            val revising = context.suggestions.any { it.writable && it.action is SuggestionAction.ReviseForAway }
            val replace = if (ctx != null && revising) revisions.replaceRead(ctx, athleteId) else null
            val at = session.deviceNow().time
            // After a write that applied another plan meanwhile ([followApplied]), the next analysis reads what it chose.
            mutableState.update {
                it.copy(
                    athleteId = athleteId,
                    context = context,
                    selectedFolderId = if (followed == appliedWrites) context.folderId else it.selectedFolderId,
                    analysedAt = at,
                    replace = replace,
                )
            }
            countWritable(athleteId, context)
        }
    }

    private fun countWritable(
        athleteId: String,
        context: AnalysisContext,
    ) = writable.update { it + (athleteId to context.suggestions.count { s -> s.writable }) }

    private fun updateThenAnalyse(transform: (AthleteSettings) -> AthleteSettings): Job {
        val athleteId = session.selectedAthleteId.value
        return updatePrefsThenAnalyse { it.withAthlete(athleteId, transform) }
    }

    /** Stores [transform] of the preferences, then analyses again unless another athlete was selected meanwhile. */
    private fun updatePrefsThenAnalyse(transform: (AppPreferences) -> AppPreferences): Job {
        val athleteId = session.selectedAthleteId.value
        return scope.launch {
            if (updatePrefs(transform) && athleteId == session.selectedAthleteId.value) analyse().join()
        }
    }

    /** Stores [transform] of the preferences; false after reporting why the preferences file could not be written. */
    private suspend fun updatePrefs(transform: (AppPreferences) -> AppPreferences): Boolean =
        try {
            session.services.prefsIo("use") { it.update(transform) }
            true
        } catch (e: PreferencesException) {
            mutableState.update { it.copy(error = e.message) }
            false
        }

    /**
     * This state without the listed edits, accept context, pending confirmation and what a revision replaces, which may
     * rest on inputs that no longer hold.
     */
    private fun SuggestionsState.withoutActions() =
        copy(context = context?.copy(suggestions = emptyList(), accept = null), confirming = null, replace = null)

    companion object {
        const val PLAN_DETAILS_OUTDATED = "Plan details in intervals.icu are out of date; they'll update on the next edit."
        const val GOAL_OTHER_ATHLETE = "This plan's goal belongs to another account or athlete and was not changed."

        /** [AcceptResult.NotWritable.reason] while the analysed plan's method is unknown (AC 63). */
        const val METHOD_UNKNOWN_REASON = "choose the plan's training method before accepting"

        private const val CHECK_INTERVALS_MESSAGE = "Check intervals.icu for the workout and the applied plan."

        private const val CHECK_THRESHOLD_MESSAGE = "Check the Run threshold pace in intervals.icu."

        private const val CHECK_CALENDAR_MESSAGE = "Check the workout on the calendar in intervals.icu."
    }
}
