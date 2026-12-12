package com.runningcoach.ui

import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.CreateResult
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.PlanDetailsWriteResult
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** An Away card, [suggestion], to write from [ctx]'s analysis. */
private class Revision(
    val suggestion: Suggestion,
    val ctx: AcceptContext,
    val athleteId: String,
    val selectionEpoch: Long,
)

/**
 * Analyses a plan folder for the selected athlete, and again whenever another athlete is selected. Analysis, reject,
 * goal edits and thresholds go through [session]'s services; an Away card's revised plan is written in the place of
 * what its card shows it replaces ([SuggestionsState.replace], SPEC AC 69). Accept follows the desktop's model: each
 * write shows its result and leaves the analysis out of date, except a Busy or NotWritable refusal, which keeps what
 * was analysed (the page still reads its unfinished writes before showing cards again). Every guard checks the
 * selection epoch, so a switch away and back (A→B→A) between the ask and the answer counts as a change (B-47); the
 * epoch reaches the session's engines for UI and result acceptance only, and a desktop engine gains no mid-write
 * refusals (B-R6). What each screen may accept here ([AcceptPolicy]) is the only platform difference.
 */
internal class SuggestionsHolder(
    private val session: SuggestionsSession,
    private val scope: CoroutineScope,
    internal val policy: AcceptPolicy,
    private val gate: PlanHistoryGate,
) {
    private val mutableState =
        MutableStateFlow(SuggestionsState(athleteId = session.selectedAthleteId.value, selectionEpoch = session.selectionEpoch))
    val state: StateFlow<SuggestionsState> = mutableState.asStateFlow()

    /** The athlete this holder analyses for now, which the screen reads its gate and recovery by. */
    val athleteId: String? get() = state.value.athleteId

    /** The selected athlete, as the session says it now. */
    val selectedAthleteId: String get() = session.selectedAthleteId.value

    /** The selection epoch this holder's state was read under (B-47). */
    val selectionEpoch: Long get() = session.selectionEpoch

    /** One analysis at a time: a new one cancels the one in progress, so a superseded analysis stops reading (B-2). */
    private val loads =
        PortableLoadRunner(scope, { loadErrorText(it, session) }, session::log) { loading, error ->
            mutableState.update { it.copy(loading = loading, error = error) }
        }

    private val writes = SuggestionsWriting(scope, session)

    // Bumped by [followApplied], so an analysis that began before it never puts back the folder it read.
    private var appliedWrites = 0L

    /** The folder the user chose with [selectFolder] since the analysis last followed the applied plan, if any (RR-1). */
    private var picked: Long? = null
    private var goalEditGeneration = 0L
    private var revisionInFlight: Revision? = null
    private var revisionNeedsAnalysis = false
    private var analysisGeneration = 0L

    private val mutableChanges = MutableStateFlow(0)

    /**
     * Bumped by every write this holder ran, whatever it wrote or refused, so the shells turn it into one
     * [com.runningcoach.app.AppEvent.SuggestionWritten]: a revision applies a plan the plan builder reads again.
     */
    val changes: StateFlow<Int> = mutableChanges.asStateFlow()

    // An Away card's revised plan, written in the place of what its card shows it replaces (SPEC AC 69).
    private val revisionWrite =
        ReplaceWrite<Revision>(
            scope,
            session,
            { r, athleteId, token ->
                session.reviseAway(r.suggestion, r.ctx, athleteId, r.selectionEpoch, token)
            },
            {},
            { athleteId, result, replaced ->
                revisionInFlight?.let { showRevision(athleteId, it.selectionEpoch, result, replaced) }
            },
            { athleteId, failure ->
                // The write ran and stopped; its error stays shown, not stale.
                revisionInFlight?.let { stopped(athleteId, it.selectionEpoch, failure, CHECK_INTERVALS_MESSAGE) }
            },
            {},
            // Not stale: a stopped revision's error stays shown; a returned result is analysed again by [showRevision].
            onApplied = { athleteId, folderId -> followApplied(athleteId, folderId, markStale = false) },
            onReread = { athleteId, read ->
                mutableState.update { current ->
                    if (revisionInFlight?.selectionEpoch == session.selectionEpoch &&
                        athleteId == session.selectedAthleteId.value &&
                        read.token.planId == current.context?.accept?.folderId
                    ) {
                        current.copy(replace = ReplaceRead(athleteId, read, changed = true))
                    } else {
                        current
                    }
                }
            },
            onFinished = {
                val running = revisionInFlight
                val analyseAfterRecovery = revisionNeedsAnalysis
                revisionInFlight = null
                revisionNeedsAnalysis = false
                if (running != null) {
                    finishWrite(running.athleteId, running.selectionEpoch, CHECK_INTERVALS_MESSAGE, analyseAfterRecovery)
                }
            },
        )

    init {
        // Whether a write runs is shown as soon as it starts (B-R7, B-26): the session's gate and this holder's own
        // writes, both through [SuggestionsWriting], collected into the state the screen reads.
        scope.launch { writes.writing.collect { writing -> mutableState.update { it.copy(writing = writing) } } }
        scope.launch {
            session.selectionChanges.collect { selection ->
                if (state.value.athleteId != selection.athleteId || state.value.selectionEpoch != selection.epoch) {
                    // Never carry one athlete's cards across a selection epoch, even if a quick A→B→A is conflated by StateFlow.
                    mutableState.update { SuggestionsState(athleteId = selection.athleteId, selectionEpoch = selection.epoch) }
                    picked = null
                    revisionWrite.clear()
                    if (!gate.partialHistory) analyse()
                }
            }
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
     * After an applying plan write for [athleteId] (the plan builder's or a Realign write): the analysis is out of
     * date, and the next one reads [folderId], the plan the write applied, or, when null, its outcome unknown,
     * whichever plan is applied then, never the folder the last analysis read, which may be the plan it replaced. A
     * folder the user picked that was not the applied plan the last analysis read, so not the plan replaced, stays
     * theirs (RR-1); one that is the applied plan now, or no longer in the owner's plans, is dropped. Nothing for an
     * athlete no longer selected, whose analysis starts on its applied plan when selected again. With [markStale]
     * false the analysis is not marked out of date, for a caller that analyses again itself or must keep an error
     * shown (an Away revision, RR-3).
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

    /** Analyses folder [id] instead, unless a write is in flight (Q1); a pending threshold confirmation is dropped. */
    fun selectFolder(id: Long): Job {
        if (state.value.writing) return completedJob()
        picked = id
        mutableState.update { it.copy(selectedFolderId = id, result = null, confirming = null) }
        return analyse()
    }

    /** Records [id] as the selected folder's method when none is recorded, then analyses it again (AC 63). */
    fun chooseMethod(id: MethodId): Job = analyseWith(methodOverride = id)

    /**
     * Stores [s]'s fingerprint for the selected athlete, so later analyses omit it (AC 96), and drops it from the
     * list. A threshold confirmation raised for [s] is dropped at once, so nothing rejected stays ready to write.
     * Nothing is stored when the selection moved on, or a write is in flight (Q1).
     */
    fun reject(s: Suggestion): Job {
        val epoch = session.selectionEpoch
        val current = state.value
        val context = current.context ?: return completedJob()
        if (!current.isCurrent(epoch) || s !in context.suggestions) return completedJob()
        if (current.confirming?.write == s.action) cancelThreshold()
        val athleteId = session.selectedAthleteId.value
        if (!writes.begin()) return completedJob()
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                session.reject(athleteId, s.fingerprint, epoch)
                if (session.selectedAthleteId.value == athleteId && session.selectionEpoch == epoch) {
                    mutableState.update { st ->
                        st.copy(
                            context =
                                st.context?.let { c ->
                                    c.copy(suggestions = c.suggestions.filter { it.fingerprint != s.fingerprint })
                                },
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (session.selectedAthleteId.value == athleteId && session.selectionEpoch == epoch) {
                    mutableState.update { it.copy(error = session.errorText(e)) }
                }
            } finally {
                writes.finish()
            }
        }
    }

    /**
     * Does what accepting [s] does ([Suggestion.action]) and shows the result, after every guard holds: the analysis
     * and the epoch it was read under are still current, the card is in the shown analysis, nothing is loading and no
     * write is in flight (Q1), and this device accepts the card's kind ([AcceptPolicy]). A goal card's update is
     * stored in the plan's record and its shared folder details without touching pace bands; a threshold card only
     * asks for confirmation ([confirmThreshold]); an Away card's revised plan is written in the place of what its
     * card shows it replaces, nothing while that is unread; a calendar workout's edit is written to that calendar
     * event alone; anything else is written through the session's accept. Each write analyses again after anything
     * that may have written or a Stale refusal.
     */
    fun accept(s: Suggestion): Job {
        val epoch = session.selectionEpoch
        val current = state.value
        val context = current.context ?: return completedJob()
        if (!current.isCurrent(epoch) || s !in context.suggestions) return completedJob()
        if (current.loading || current.writing) return completedJob()
        if (unavailable(s, context) != null) return completedJob()
        return when (val action = s.action) {
            is SuggestionAction.StoreGoal -> {
                val record = context.record ?: return completedJob()
                editGoal(record, action.update.goalSec, DtoMapping.goalBeforeLayoffRecord(action.update.from), epoch)
            }
            is SuggestionAction.WriteThreshold -> {
                mutableState.update { it.copy(confirming = PendingThreshold(session.selectedAthleteId.value, action)) }
                completedJob()
            }
            SuggestionAction.WorkoutEdit, null -> acceptEdit(s, epoch)
            SuggestionAction.CalendarEdit -> acceptCalendar(s, epoch)
            SuggestionAction.TrimWeek -> if (s.calendarWorkout) acceptCalendar(s, epoch) else acceptEdit(s, epoch)
            is SuggestionAction.ReviseForAway -> {
                val athleteId = session.selectedAthleteId.value
                val ctx = context.accept
                val read = current.replace?.applying(athleteId)
                if (ctx == null || read == null) {
                    completedJob()
                } else if (writes.begin()) {
                    val revision = Revision(s, ctx, athleteId, epoch)
                    revisionInFlight = revision
                    revisionWrite.launch(athleteId, revision, read)
                } else {
                    completedJob()
                }
            }
            // A Realign card is accepted on its own card, which [RealignHolder] writes.
            is SuggestionAction.Realign -> completedJob()
        }
    }

    /**
     * Whether this device declines [s] in place of its Accept: the applied-plan rule for an Away revision of a picked
     * plan that isn't applied where the policy writes no non-applied plan (B-12), then [AcceptPolicy], which always
     * accepts a Realign card.
     */
    private fun unavailable(
        s: Suggestion,
        context: AnalysisContext,
    ): String? =
        if (s.action is SuggestionAction.ReviseForAway &&
            !policy.acceptsNonApplied &&
            !(context.folderId == null || context.folderId == context.appliedFolderId)
        ) {
            APPLIED_PLAN_REQUIRED
        } else {
            policy.unavailableReason(s, context)
        }

    /**
     * Shows [result], the revised plan's write for [athleteId] in the place of what the card's read [replaced] named,
     * then analyses again unless it was Busy.
     */
    private suspend fun showRevision(
        athleteId: String,
        epoch: Long,
        result: CreateResult,
        replaced: ReplaceInfo?,
    ) {
        if (athleteId != session.selectedAthleteId.value || epoch != session.selectionEpoch) return
        // A written revision is the applied plan now, and the one to analyse.
        val written = (result as? CreateResult.Success)?.folderId
        if (written != null) picked = null
        mutableState.update { it.copy(revision = result, replaced = replaced, selectedFolderId = written ?: it.selectedFolderId) }
        revisionNeedsAnalysis = result !is CreateResult.Busy
    }

    private fun acceptEdit(
        s: Suggestion,
        epoch: Long,
    ): Job {
        val athleteId = session.selectedAthleteId.value
        return launchWrite(athleteId, epoch, CHECK_INTERVALS_MESSAGE) {
            val ctx = state.value.context?.accept ?: return@launchWrite AcceptResult.NotWritable(METHOD_UNKNOWN_REASON)
            session.accept(s, ctx, athleteId, epoch)
        }
    }

    /** Writes [s], an edit of a calendar workout that is not part of a plan, as the last analysis read that calendar. */
    private fun acceptCalendar(
        s: Suggestion,
        epoch: Long,
    ): Job {
        val athleteId = session.selectedAthleteId.value
        return launchWrite(athleteId, epoch, CHECK_CALENDAR_MESSAGE) {
            val check = state.value.context?.calendar ?: return@launchWrite AcceptResult.Stale
            session.acceptCalendar(s, check, athleteId, epoch)
        }
    }

    /** Shows [result]; whether the analysis is out of date after it: after anything that may have written, or a Stale refusal. */
    private fun showAccepted(result: AcceptResult): Boolean {
        mutableState.update { it.copy(result = result) }
        return when (result) {
            is AcceptResult.Success, is AcceptResult.VerificationFailed, is AcceptResult.Failure, AcceptResult.Stale -> true
            is AcceptResult.NotWritable, AcceptResult.Busy -> false
        }
    }

    /**
     * Runs [write] for [athleteId], refused with nothing sent when the selection moved on meanwhile, and shows its
     * result, then analyses again when [show] says the listed edits are out of date; a thrown failure drops the listed
     * edits, with [check] saying what to look at in intervals.icu.
     */
    private fun launchWrite(
        athleteId: String,
        epoch: Long,
        check: String,
        write: suspend () -> AcceptResult,
    ): Job {
        mutableState.update { it.copy(error = null, result = null, revision = null) }
        if (!writes.begin()) return completedJob()
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var analyseAfterRecovery = false
            var stoppedMessage: String? = null
            try {
                if (session.selectedAthleteId.value != athleteId || session.selectionEpoch != epoch) return@launch
                val result = stoppable({ e -> stoppedMessage = stopped(athleteId, epoch, e, check) }) { write() }
                if (result == null) {
                    analyseAfterRecovery = gate.partialHistory
                    return@launch
                }
                if (session.selectedAthleteId.value != athleteId || session.selectionEpoch != epoch) return@launch
                analyseAfterRecovery = showAccepted(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                stoppedMessage = stopped(athleteId, epoch, e, check)
                analyseAfterRecovery = gate.partialHistory
            } finally {
                finishWrite(athleteId, epoch, check, analyseAfterRecovery, stoppedMessage)
            }
        }
    }

    /** Reports [failure] of a write for [athleteId], after which what was written is unknown, with [check] to look at. */
    private fun stopped(
        athleteId: String,
        epoch: Long,
        failure: Exception,
        check: String,
    ): String? {
        if (athleteId != session.selectedAthleteId.value || epoch != session.selectionEpoch) return null
        session.log("Suggestions write failed: ${failure::class.simpleName}")
        val message = "Accepting stopped: ${session.errorText(failure)} $check"
        mutableState.update { it.withoutActions().copy(error = message) }
        return message
    }

    /** Refreshes recovery while this holder still owns the write lock, then releases it and reports the change. */
    private suspend fun finishWrite(
        athleteId: String,
        epoch: Long,
        check: String,
        analyseAfterRecovery: Boolean = false,
        restoreError: String? = null,
    ) {
        try {
            session.afterWrite()
            if (analyseAfterRecovery &&
                session.selectedAthleteId.value == athleteId &&
                session.selectionEpoch == epoch
            ) {
                analyse().join()
            }
            if (restoreError != null &&
                session.selectedAthleteId.value == athleteId &&
                session.selectionEpoch == epoch
            ) {
                mutableState.update { it.copy(error = restoreError) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            recoveryFailed(athleteId, epoch, e)
        } finally {
            mutableChanges.update { it + 1 }
            writes.finish()
        }
    }

    private fun recoveryFailed(
        athleteId: String,
        epoch: Long,
        failure: Exception,
    ) {
        if (athleteId != session.selectedAthleteId.value || epoch != session.selectionEpoch) return
        session.log("Suggestions recovery refresh failed: ${failure::class.simpleName}")
        mutableState.update { it.copy(error = CHECK_UNFINISHED_WRITES) }
    }

    /** Dismisses the threshold confirmation without sending anything. */
    fun cancelThreshold() = mutableState.update { it.copy(confirming = null) }

    /**
     * Writes the confirmed threshold card's T pace to the Run sport settings of the athlete it was analysed for, still
     * selected, through the session's threshold writer, which refuses a card that is out of date; shows the result,
     * Busy included (SPEC AC 88-92).
     */
    fun confirmThreshold(): Job {
        val pending = state.value.confirming ?: return completedJob()
        mutableState.update { it.copy(confirming = null) }
        // The card was analysed under the state's epoch; a selection that moved on since refuses the write (B-47).
        if (pending.athleteId != session.selectedAthleteId.value || state.value.selectionEpoch != session.selectionEpoch) {
            return completedJob()
        }
        return launchWrite(pending.athleteId, session.selectionEpoch, CHECK_THRESHOLD_MESSAGE) {
            session.threshold(pending.athleteId, pending.write)
        }
    }

    /**
     * Stores [seconds] as the analysed plan's goal, replacing any goal a layoff card moved, then analyses again (SPEC
     * AC 83, 86); the plan view offers it whenever the plan has a record.
     */
    fun setGoal(seconds: Int): Job {
        val current = state.value
        val epoch = session.selectionEpoch
        val record = current.context?.record ?: return completedJob()
        if (!current.isCurrent(epoch)) return completedJob()
        return editGoal(record, seconds, null, epoch)
    }

    /** The writer opens recovery before changing the local record, then syncs the shared folder details. */
    private fun editGoal(
        record: PlanRecord,
        seconds: Int,
        beforeLayoff: GoalBeforeLayoffRecord?,
        epoch: Long,
    ): Job {
        val athleteId = session.selectedAthleteId.value
        if (!writes.begin()) return completedJob()
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var analyseAfterRecovery = false
            var restoreError: String? = null
            try {
                if (session.selectedAthleteId.value != athleteId || session.selectionEpoch != epoch) return@launch
                if (record.ownerId != session.ownerId || record.athleteId != athleteId) {
                    mutableState.update { it.copy(error = GOAL_OTHER_ATHLETE) }
                    return@launch
                }
                val result = session.editGoal(record, seconds, beforeLayoff)
                if (session.selectedAthleteId.value != athleteId || session.selectionEpoch != epoch) return@launch
                when (result) {
                    PlanDetailsWriteResult.Verified -> {
                        mutableState.update {
                            it.copy(
                                error = null,
                                planDetailsNotice = null,
                                notice = GOAL_SAVED_NOTICE.takeIf { policy.saysGoalSaved },
                            )
                        }
                        analyseAfterRecovery = true
                    }
                    PlanDetailsWriteResult.Busy -> {
                        mutableState.update { it.copy(error = GOAL_BUSY_MESSAGE) }
                    }
                    is PlanDetailsWriteResult.Refused -> {
                        mutableState.update { it.copy(error = result.message) }
                        restoreError = result.message
                        analyseAfterRecovery = true
                    }
                    is PlanDetailsWriteResult.Uncertain -> {
                        mutableState.update {
                            if (policy.saysGoalSaved) {
                                it.copy(error = null, planDetailsNotice = result.message)
                            } else {
                                it.copy(planDetailsNotice = PLAN_DETAILS_OUTDATED)
                            }
                        }
                        analyseAfterRecovery = true
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (session.selectedAthleteId.value == athleteId && session.selectionEpoch == epoch) {
                    session.log("Suggestions write failed: ${e::class.simpleName}")
                    mutableState.update {
                        it.withoutActions().copy(error = "Saving the goal stopped: ${session.errorText(e)} $CHECK_PLAN_DETAILS_MESSAGE")
                    }
                }
            } finally {
                finishWrite(athleteId, epoch, CHECK_PLAN_DETAILS_MESSAGE, analyseAfterRecovery, restoreError)
            }
        }
    }

    private fun analyseWith(methodOverride: MethodId?): Job {
        // This analysis reads the inputs as they are now, so a change marked before it is covered.
        revisionWrite.clear()
        val selected = session.selectedAthleteId.value
        val epoch = session.selectionEpoch
        val generation = ++analysisGeneration
        val previousReplace = state.value.replace
        mutableState.update {
            if (it.athleteId == selected) {
                it.copy(stale = false)
            } else {
                // Run for another athlete selected before the switch reset it: nothing of the last athlete's analysis,
                // its pending confirmation, what its Apply replaces or its picked folder is this one's.
                it.copy(
                    athleteId = selected,
                    selectionEpoch = epoch,
                    context = null,
                    confirming = null,
                    replace = null,
                    selectedFolderId = null,
                    stale = false,
                )
            }
        }
        var replacementError: String? = null
        val load =
            loads.launch {
                // Until this analysis succeeds, the previous one's cards belong to another folder or to the plan before a write.
                mutableState.update { it.withoutActions() }
                val athleteId = selected
                val followed = appliedWrites
                val context = session.analyse(state.value.selectedFolderId, methodOverride)
                if (session.selectedAthleteId.value != athleteId || session.selectionEpoch != epoch) return@launch
                // What an Away card's Apply replaces is read with the analysis, so the card shows it from the start, only
                // for a card this device writes: any folder on the desktop, the applied plan's where a picked plan that
                // isn't applied is refused (B-8, B-12).
                val ctx = context.accept
                val revising =
                    context.suggestions.any { s ->
                        s.writable && s.action is SuggestionAction.ReviseForAway && unavailable(s, context) == null
                    }
                val freshReplace =
                    if (ctx != null && revising) {
                        readReplacement(ctx, athleteId, epoch) { replacementError = it }
                    } else {
                        null
                    }
                val replace =
                    freshReplace
                        ?.takeIf {
                            previousReplace?.changed == true && previousReplace.prompt?.token == it.prompt?.token
                        }?.copy(changed = true) ?: freshReplace
                if (session.selectedAthleteId.value != athleteId || session.selectionEpoch != epoch) return@launch
                val at = session.now()
                // After a write that applied another plan meanwhile ([followApplied]), the next analysis reads what it chose.
                mutableState.update {
                    it.copy(
                        athleteId = athleteId,
                        selectionEpoch = epoch,
                        context = context,
                        selectedFolderId = if (followed == appliedWrites) context.folderId else it.selectedFolderId,
                        analysedAt = at,
                        replace = replace,
                    )
                }
            }
        load.invokeOnCompletion {
            val error = replacementError
            if (error != null &&
                generation == analysisGeneration &&
                session.selectedAthleteId.value == selected &&
                session.selectionEpoch == epoch
            ) {
                mutableState.update { it.copy(error = error) }
            }
        }
        return load
    }

    /** What the analysis's Away card would replace, read without writing; a failure stays visible and keeps Apply off. */
    private suspend fun readReplacement(
        ctx: AcceptContext,
        athleteId: String,
        epoch: Long,
        onFailure: (String) -> Unit,
    ): ReplaceRead {
        val result =
            try {
                session.replacing(ctx, athleteId, epoch)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onFailure("Could not check the applied plan: ${session.errorText(e)}")
                return ReplaceRead(athleteId, null)
            }
        when (result) {
            is CreateResult.Failure ->
                if (!(policy.acceptsNonApplied && result.message == PlanWriter.NOT_APPLIED)) onFailure(result.message)
            CreateResult.Busy -> onFailure("Another plan write is in progress. Try again.")
            else -> Unit
        }
        return ReplaceRead(athleteId, result as? CreateResult.NeedsReplaceConfirmation)
    }

    /** This state without the listed edits, accept context, pending confirmation and what a revision replaces, which may rest on inputs that no longer hold. */
    private fun SuggestionsState.withoutActions() =
        copy(context = context?.copy(suggestions = emptyList(), accept = null), confirming = null, replace = null)

    /** Whether this state is still the selected athlete's, at the [epoch] it was read under (B-47: A→B→A counts). */
    private fun SuggestionsState.isCurrent(epoch: Long): Boolean = athleteId == session.selectedAthleteId.value && selectionEpoch == epoch

    companion object {
        const val PLAN_DETAILS_OUTDATED = "Plan details in intervals.icu are out of date; they'll update on the next edit."
        const val GOAL_SAVED_NOTICE = "Goal saved and plan details updated."
        const val GOAL_OTHER_ATHLETE = "This plan's goal belongs to another account or athlete and was not changed."

        const val GOAL_BUSY_MESSAGE = "Another plan-details write is in progress. Try again."

        /** [AcceptResult.NotWritable.reason] while the analysed plan's method is unknown (AC 63). */
        const val METHOD_UNKNOWN_REASON = "choose the plan's training method before accepting"

        const val CHECK_INTERVALS_MESSAGE = "Check intervals.icu for the workout and the applied plan."

        const val CHECK_CALENDAR_MESSAGE = "Check the calendar event in intervals.icu."

        const val CHECK_THRESHOLD_MESSAGE = "Check the Run threshold pace in intervals.icu."

        const val CHECK_PLAN_DETAILS_MESSAGE = "Check the plan goal in intervals.icu before retrying."

        const val CHECK_UNFINISHED_WRITES = "Could not check unfinished writes. Try Refresh."
    }
}

/**
 * Loads [e] for [session], the wording Suggestions gives its own loads on every platform (SPEC QA-17): what went
 * wrong in plain words and its HTTP status when there was one, never the request line; a coached athlete's refusal
 * says their name, as it did on both platforms before.
 */
internal fun loadErrorText(
    e: IntervalsApiException,
    session: SuggestionsSession,
): String = session.errorText(e)
