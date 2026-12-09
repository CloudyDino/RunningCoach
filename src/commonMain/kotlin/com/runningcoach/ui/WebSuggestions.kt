package com.runningcoach.ui

import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.CalendarCheck
import com.runningcoach.app.CreateResult
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.PlanDetailsWriteResult
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.ReplaceToken
import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.PlanRecord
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
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock

internal interface WebSuggestionsSession {
    val athleteId: String
    val selectionEpoch: Long

    suspend fun analyse(): AnalysisContext

    /** Analyses the owner's folder [folderId] instead, by default the applied plan, as the desktop's plan picker does. */
    suspend fun analyse(folderId: Long?): AnalysisContext = analyse()

    suspend fun reject(
        athleteId: String,
        fingerprint: String,
    )

    suspend fun accept(
        suggestion: Suggestion,
        context: AcceptContext,
        athleteId: String,
    ): AcceptResult

    suspend fun acceptForSelection(
        suggestion: Suggestion,
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
    ): AcceptResult = accept(suggestion, context, athleteId)

    suspend fun acceptCalendar(
        suggestion: Suggestion,
        check: CalendarCheck,
        athleteId: String,
    ): AcceptResult = AcceptResult.NotWritable("Calendar workout Accept is unavailable.")

    suspend fun acceptCalendarForSelection(
        suggestion: Suggestion,
        check: CalendarCheck,
        athleteId: String,
        selectionEpoch: Long,
    ): AcceptResult = acceptCalendar(suggestion, check, athleteId)

    suspend fun threshold(
        athleteId: String,
        action: SuggestionAction.WriteThreshold,
    ): AcceptResult

    suspend fun editGoal(
        record: PlanRecord,
        seconds: Int,
        beforeLayoff: GoalBeforeLayoffRecord?,
    ): PlanDetailsWriteResult

    suspend fun replacing(
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
    ): CreateResult = CreateResult.Failure("preflight", "Plan revisions are unavailable.")

    suspend fun reviseAway(
        suggestion: Suggestion,
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
        token: ReplaceToken,
    ): CreateResult = CreateResult.Failure("preflight", "Plan revisions are unavailable.")

    fun errorText(error: Exception): String
}

internal data class WebSuggestionsState(
    val athleteId: String? = null,
    val selectionEpoch: Long? = null,
    val loading: Boolean = false,
    val writing: Boolean = false,
    val context: AnalysisContext? = null,
    val result: AcceptResult? = null,
    val error: String? = null,
    val notice: String? = null,
    val confirming: PendingThreshold? = null,
    val picked: Long? = null,
    val analysedAt: LocalTime? = null,
    val replace: ReplaceRead? = null,
    val revision: CreateResult? = null,
    val replaced: ReplaceInfo? = null,
)

/**
 * Owns one analysis, of the plan picked ([selectFolder]) or else the applied one, and discards results for a selection or
 * load that has since changed; [now] is when an analysis finished, shown as the desktop shows it. Only an explicit pick
 * is kept ([WebSuggestionsState.picked]), and only while it is another plan than the applied one, so an analysis
 * follows the applied plan as it changes, here or elsewhere.
 */
internal class WebSuggestionsHolder(
    private val session: WebSuggestionsSession,
    private val scope: CoroutineScope,
    private val now: () -> LocalTime = ::localTimeNow,
    private val afterWrite: suspend () -> Unit,
) {
    private val mutable = MutableStateFlow(WebSuggestionsState())
    val state: StateFlow<WebSuggestionsState> = mutable.asStateFlow()
    private val mutableChanges = MutableStateFlow(0)
    val changes: StateFlow<Int> = mutableChanges.asStateFlow()
    private var generation = 0L
    val selectionEpoch get() = session.selectionEpoch

    fun load(): Job {
        if (state.value.writing) return scope.launch {}
        val athlete = session.athleteId
        val epoch = session.selectionEpoch
        val current = ++generation
        val same = state.value.athleteId == athlete && state.value.selectionEpoch == epoch
        val folderId = state.value.picked.takeIf { same }
        val replaceChanged =
            state.value.replace
                ?.takeIf { it.athleteId == athlete && same }
                ?.changed == true
        mutable.value =
            WebSuggestionsState(
                athleteId = athlete,
                selectionEpoch = epoch,
                loading = true,
                result = state.value.result.takeIf { same },
                notice = state.value.notice.takeIf { same },
                revision = state.value.revision.takeIf { same },
                replaced = state.value.replaced.takeIf { same },
                picked = folderId,
            )
        return scope.launch {
            try {
                val context = if (folderId == null) session.analyse() else session.analyse(folderId)
                // Revisions replace the applied plan only, so only its replacement is read.
                val revising =
                    context.showsAppliedPlan &&
                        context.suggestions.any { it.writable && it.action is SuggestionAction.ReviseForAway }
                val replace =
                    if (revising && context.accept != null) {
                        val read =
                            try {
                                session.replacing(context.accept, athlete, epoch) as? CreateResult.NeedsReplaceConfirmation
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                if (isCurrent(athlete, epoch, current)) mutable.update { it.copy(error = session.errorText(e)) }
                                null
                            }
                        ReplaceRead(athlete, read, replaceChanged)
                    } else {
                        null
                    }
                if (isCurrent(athlete, epoch, current)) {
                    // A pick that is the applied plan now, or no longer exists, is dropped.
                    val kept = folderId?.takeIf { it == context.folderId && it != context.appliedFolderId }
                    mutable.update {
                        it.copy(context = context, replace = replace, loading = false, picked = kept, analysedAt = now())
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isCurrent(athlete, epoch, current)) {
                    mutable.update { it.copy(loading = false, error = session.errorText(e)) }
                }
            }
        }
    }

    /** Analyses folder [id] instead, unless a write is in flight. */
    fun selectFolder(id: Long): Job {
        if (state.value.writing) return scope.launch {}
        mutable.update { it.copy(picked = id, result = null, confirming = null) }
        return load()
    }

    /** Drops the plan picked, so the next analysis is of the applied plan, as after the web applies a new one. */
    fun followApplied() = mutable.update { it.copy(picked = null) }

    fun accept(suggestion: Suggestion) {
        val current = state.value
        val context = current.context ?: return
        if (current.loading ||
            current.writing ||
            current.athleteId != session.athleteId ||
            current.selectionEpoch != session.selectionEpoch ||
            suggestion !in context.suggestions
        ) {
            return
        }
        if (!suggestion.writable ||
            (!context.showsAppliedPlan && actionRequiresAppliedPlan(suggestion.action))
        ) {
            return
        }
        when (val action = suggestion.action) {
            is SuggestionAction.WriteThreshold ->
                mutable.update { it.copy(confirming = PendingThreshold(session.athleteId, action)) }
            SuggestionAction.WorkoutEdit, null -> {
                if (suggestion.calendarWorkout) return
                val acceptContext = context.accept ?: return
                val selectionEpoch = current.selectionEpoch
                write(current.athleteId, {
                    session.acceptForSelection(suggestion, acceptContext, current.athleteId, selectionEpoch)
                }) { st, result ->
                    st.copy(result = result)
                }
            }
            SuggestionAction.CalendarEdit -> {
                if (!suggestion.calendarWorkout) return
                val calendar = context.calendar ?: return
                val selectionEpoch = current.selectionEpoch
                write(current.athleteId, {
                    session.acceptCalendarForSelection(suggestion, calendar, current.athleteId, selectionEpoch)
                }) { st, result ->
                    st.copy(result = result)
                }
            }
            SuggestionAction.TrimWeek -> {
                if (suggestion.calendarWorkout) {
                    val calendar = context.calendar ?: return
                    val selectionEpoch = current.selectionEpoch
                    write(current.athleteId, {
                        session.acceptCalendarForSelection(suggestion, calendar, current.athleteId, selectionEpoch)
                    }) { st, result ->
                        st.copy(result = result)
                    }
                } else {
                    val acceptContext = context.accept ?: return
                    val selectionEpoch = current.selectionEpoch
                    write(current.athleteId, {
                        session.acceptForSelection(suggestion, acceptContext, current.athleteId, selectionEpoch)
                    }) { st, result ->
                        st.copy(result = result)
                    }
                }
            }
            is SuggestionAction.StoreGoal -> {
                val record = context.record ?: return
                saveGoal(record, action.update.goalSec, DtoMapping.goalBeforeLayoffRecord(action.update.from))
            }
            is SuggestionAction.ReviseForAway -> {
                val acceptContext = context.accept ?: return
                val athleteId = current.athleteId
                val replacement = current.replace?.applying(athleteId) ?: return
                val epoch = current.selectionEpoch
                write(athleteId, {
                    session.reviseAway(suggestion, acceptContext, athleteId, epoch, replacement.token)
                }) { st, result ->
                    if (result is CreateResult.NeedsReplaceConfirmation) {
                        st.copy(
                            revision = null,
                            replace = ReplaceRead(athleteId, result, changed = true),
                            replaced = result.info,
                        )
                    } else {
                        st.copy(revision = result, replaced = replacement.info)
                    }
                }
            }
            else -> Unit
        }
    }

    fun cancelThreshold() = mutable.update { it.copy(confirming = null) }

    fun reject(suggestion: Suggestion) {
        val current = state.value
        val context = current.context ?: return
        val athlete = current.athleteId ?: return
        val epoch = current.selectionEpoch ?: return
        if (current.loading ||
            current.writing ||
            athlete != session.athleteId ||
            epoch != session.selectionEpoch ||
            suggestion !in context.suggestions
        ) {
            return
        }
        val revision = ++generation
        mutable.update { it.copy(writing = true, confirming = null, error = null) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                session.reject(athlete, suggestion.fingerprint)
                if (isCurrent(athlete, epoch, revision)) {
                    mutable.update { st ->
                        st.copy(
                            context =
                                st.context?.let { c ->
                                    c.copy(suggestions = c.suggestions.filterNot { it.fingerprint == suggestion.fingerprint })
                                },
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isCurrent(athlete, epoch, revision)) mutable.update { it.copy(error = session.errorText(e)) }
            } finally {
                mutable.update { it.copy(writing = false) }
                if (session.athleteId != athlete || session.selectionEpoch != epoch) mutableChanges.update { it + 1 }
            }
        }
    }

    fun confirmThreshold() {
        val pending = state.value.confirming ?: return
        if (state.value.writing || pending.athleteId != session.athleteId || state.value.selectionEpoch != session.selectionEpoch) {
            cancelThreshold()
            return
        }
        write(pending.athleteId, { session.threshold(pending.athleteId, pending.write) }) { st, result -> st.copy(result = result) }
    }

    fun setGoal(seconds: Int) {
        val current = state.value
        val record = current.context?.record ?: return
        if (current.loading ||
            current.writing ||
            current.athleteId != session.athleteId ||
            current.selectionEpoch != session.selectionEpoch
        ) {
            return
        }
        saveGoal(record, seconds, null)
    }

    private fun saveGoal(
        record: PlanRecord,
        seconds: Int,
        beforeLayoff: GoalBeforeLayoffRecord?,
    ) {
        if (record.athleteId != session.athleteId) {
            mutable.update { it.copy(error = "This plan's goal belongs to another athlete and was not changed.") }
            return
        }
        write(record.athleteId, { session.editGoal(record, seconds, beforeLayoff) }) { st, result ->
            val message =
                when (result) {
                    PlanDetailsWriteResult.Verified -> "Goal saved and plan details updated."
                    PlanDetailsWriteResult.Busy -> WRITE_BUSY
                    is PlanDetailsWriteResult.Refused -> "${result.message} Check the saved goal."
                    is PlanDetailsWriteResult.Uncertain -> "${result.message} Check the saved goal and plan details."
                }
            st.copy(notice = message)
        }
    }

    private fun <T> write(
        athlete: String,
        operation: suspend () -> T,
        show: (WebSuggestionsState, T) -> WebSuggestionsState,
    ) {
        val epoch = session.selectionEpoch
        val current = ++generation
        mutable.update { it.copy(writing = true, confirming = null, result = null, error = null, notice = null) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = operation()
                if (isCurrent(athlete, epoch, current)) {
                    mutable.update { show(it, result).copy(context = null) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isCurrent(athlete, epoch, current)) {
                    mutable.update {
                        it.copy(
                            context = null,
                            error = "Accepting stopped: ${session.errorText(e)} Check intervals.icu before trying again.",
                        )
                    }
                }
            } finally {
                try {
                    afterWrite()
                } finally {
                    mutable.update { it.copy(writing = false, context = null, confirming = null) }
                    mutableChanges.update { it + 1 }
                }
            }
        }
    }

    private fun isCurrent(
        athlete: String,
        epoch: Long,
        current: Long,
    ): Boolean = session.athleteId == athlete && session.selectionEpoch == epoch && generation == current
}

/**
 * Whether this analysis is of the plan applied to the athlete's calendar, or of no plan.
 */
internal val AnalysisContext.showsAppliedPlan: Boolean get() = folderId == null || folderId == appliedFolderId

/** Revisions create a replacement for the applied plan; ordinary edits target the selected folder or athlete. */
internal fun actionRequiresAppliedPlan(action: SuggestionAction?): Boolean = action is SuggestionAction.ReviseForAway

/** The time now on this device's clock, in its time zone. */
internal fun localTimeNow(): LocalTime =
    Clock.System
        .now()
        .toLocalDateTime(TimeZone.currentSystemDefault())
        .time
