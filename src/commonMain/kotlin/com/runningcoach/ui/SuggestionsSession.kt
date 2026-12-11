package com.runningcoach.ui

import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.CalendarCheck
import com.runningcoach.app.CreateResult
import com.runningcoach.app.PlanDetailsWriteResult
import com.runningcoach.app.ReplaceToken
import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.concurrent.Volatile
import kotlin.time.Clock

/**
 * What the Suggestions holder reads and writes through, stated once for every platform: one analysis of the plan
 * picked or applied ([analyse]), the writes Accept, the threshold and the goal run through their services, the
 * fingerprint a Reject stores, and how a failure is said ([errorText]). A platform journals its writes and re-checks
 * its own selection inside them; the desktop restores on failure and its engines gain no mid-write refusals (B-R6).
 */
internal interface SuggestionsSession : com.runningcoach.app.SelectedAthleteSession {
    override val selectedAthleteId: StateFlow<String>

    /** The write gate every write of this device runs under; its in-flight set says whether one runs (SPEC AC 101). */
    override val writes: com.runningcoach.app.WriteAccess

    /** Analyses the picked folder, by default the applied plan; [method] answers the one method question when asked. */
    suspend fun analyse(
        folderId: Long?,
        method: MethodId?,
    ): AnalysisContext

    /** Accepts [suggestion] for [athleteId], refusing with nothing sent when [selectionEpoch] no longer holds. */
    suspend fun accept(
        suggestion: Suggestion,
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
    ): AcceptResult

    /** Writes [suggestion], an edit of a calendar workout that is not part of a plan, as the last analysis read it. */
    suspend fun acceptCalendar(
        suggestion: Suggestion,
        check: CalendarCheck,
        athleteId: String,
        selectionEpoch: Long,
    ): AcceptResult

    suspend fun threshold(
        athleteId: String,
        write: SuggestionAction.WriteThreshold,
    ): AcceptResult

    suspend fun editGoal(
        record: PlanRecord,
        seconds: Int,
        beforeLayoff: GoalBeforeLayoffRecord?,
    ): PlanDetailsWriteResult

    /** What applying a revision of the plan [context] analysed would replace for [athleteId] now, read without writing. */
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
        token: ReplaceToken?,
    ): CreateResult = CreateResult.Failure("preflight", "Plan revisions are unavailable.")

    /** Stores [fingerprint] among [athleteId]'s rejected suggestions, so later analyses omit that card (AC 96). */
    suspend fun reject(
        athleteId: String,
        fingerprint: String,
    )

    /**
     * The record of the folder [key] names as it is stored now, null when the folder has no record; [transform] runs
     * under this device's write of its preferences only when the record is this owner's for [athleteId], which is
     * then stored, so a record another owner's or athlete's is not changed and the holder says why.
     */
    suspend fun saveGoal(
        key: String,
        athleteId: String,
        transform: (PlanRecord) -> PlanRecord,
    ): PlanRecord?

    /** Says what [e] stopped: a platform's wording, or a generic line after logging any exception it didn't name. */
    fun errorText(e: Exception): String

    /** The owner then the coached athletes, so a coached athlete's refusal says whose data it is. */
    val athleteIds: List<String>

    /** The account the credential belongs to, which a goal edit checks its record against. */
    val ownerId: String

    /** When an analysis finished, on this device's clock, shown as the header's "Analysed …". */
    fun now(): LocalTime =
        Clock.System
            .now()
            .toLocalDateTime(TimeZone.currentSystemDefault())
            .time
}

/**
 * Which cards the platform's Accept writes ([unavailableReason] in place of a card's Accept, null when it accepts),
 * whether a picked plan that isn't applied is written at all ([acceptsNonApplied]) or realigned
 * ([realignOnNonApplied]), and how a Realign suggestion of such a plan is shown (SPEC 262-268). A Realign card is
 * written from its own card, whatever the policy says.
 */
internal interface AcceptPolicy {
    /** Why this device can't accept [suggestion], or null when it can; [context] is the analysis its card came from. */
    fun unavailableReason(
        suggestion: Suggestion,
        context: AnalysisContext,
    ): String?

    /** Whether a card of a plan picked that isn't applied is written here; the desktop writes any folder (B-12). */
    val acceptsNonApplied: Boolean get() = false

    /** Whether a Realign card shows on a plan picked that isn't applied; only the desktop realigns any analysed plan. */
    val realignOnNonApplied: Boolean get() = false

    /** Whether a verified goal edit says it saved; only the browser's page did before the unification. */
    val saysGoalSaved: Boolean get() = false
}

/** The desktop's policy: every writable card is offered, and a Realign card shows on any analysed plan. */
internal object DesktopAcceptPolicy : AcceptPolicy {
    override fun unavailableReason(
        suggestion: Suggestion,
        context: AnalysisContext,
    ): String? = null

    override val acceptsNonApplied = true
    override val realignOnNonApplied = true
}

/**
 * The browser's policy (SPEC 262-268): a workout or calendar edit, a week's trims, the threshold, the goal or an Away
 * revision; the rest are accepted in the desktop app.
 */
internal object BrowserAcceptPolicy : AcceptPolicy {
    override fun unavailableReason(
        suggestion: Suggestion,
        context: AnalysisContext,
    ): String? =
        when {
            suggestion.action is SuggestionAction.Realign -> null
            webAccepts(suggestion) -> null
            else -> ACCEPT_ON_DESKTOP
        }

    override val saysGoalSaved = true
}

/**
 * Whether a write for the selected athlete is in flight on this device, set before the write suspends (B-R7) and read
 * by the holder to disable its controls (Q1) and refuse a second write.
 */
internal class SuggestionsWriting(
    scope: CoroutineScope,
    session: SuggestionsSession,
) {
    private val mutable = MutableStateFlow(false)

    /** Writing now, from this device's write gate for the selected athlete or from a write this session started. */
    val writing: StateFlow<Boolean> = mutable.asStateFlow()

    @Volatile
    internal var local = false
        private set

    init {
        scope.launch {
            combine(session.selectedAthleteId, session.writes.inFlight) { selected, ids -> selected in ids }.collect { gate ->
                mutable.update { gate || local }
            }
        }
    }

    /** Starts reporting [writing]; false after [finish] clears it again. */
    internal fun begin(): Boolean {
        if (local) return false
        local = true
        mutable.update { true }
        return true
    }

    /** Stops reporting the write this holder started, whatever it wrote or refused. */
    internal fun finish() {
        local = false
        mutable.update { false }
    }
}

/** A [SuggestionsSession] whose sign-in knows each athlete's name, for the wording of a coached athlete's refusal. */
internal interface SuggestionNamer {
    val athleteName: (String) -> String
}
