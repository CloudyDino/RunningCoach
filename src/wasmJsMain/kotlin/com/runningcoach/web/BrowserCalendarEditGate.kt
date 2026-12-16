package com.runningcoach.web

import com.runningcoach.app.PENDING_CALENDAR_EDIT
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPendingWriteException
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.PreferenceResources
import com.runningcoach.domain.CalendarWorkouts
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.MoveCheck
import com.runningcoach.ui.CalendarEditGate
import com.runningcoach.ui.CalendarEditGateStatus
import com.runningcoach.ui.CalendarEditPreparation
import com.runningcoach.ui.CalendarState
import com.runningcoach.ui.DayEntry
import com.runningcoach.ui.EntryState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The browser's edit gate: what stands between choosing a calendar entry and editing it, on the device whose plan
 * history may be missing or partial. It answers the plan record, the plan history and the method question, and says
 * why an edit is refused; once the history is verified the holder prepares the edit again and the gate answers
 * [CalendarEditPreparation.Ready]. The edits themselves are the shared holder's, on the same services and durable
 * recovery as desktop's.
 */
internal class BrowserCalendarEditGate(
    private val session: BrowserSession,
    private val store: BrowserPreferencesStore,
    private val history: BrowserPlanHistory,
    private val scope: CoroutineScope,
) : CalendarEditGate {
    private val mutable = MutableStateFlow(CalendarEditGateStatus())
    override val status = mutable.asStateFlow()

    override val partialHistory = true

    // Bumped by every preparation, so a slower earlier one answers nothing (A-D58).
    private var generation = 0
    private var selected: DayEntry? = null
    private var selectedLoose = false
    private var externalMethod: MethodId? = null

    // The last preparation's applied plan, which "Continue" starts the history for.
    private var appliedPlanId: Long? = null

    override suspend fun prepare(
        entry: DayEntry,
        calendar: CalendarState,
    ): CalendarEditPreparation {
        generation++
        mutable.value = CalendarEditGateStatus()
        selected = entry
        selectedLoose = isLoose(entry, calendar)
        externalMethod = null
        appliedPlanId = calendar.appliedPlanId
        mutable.value = CalendarEditGateStatus(loading = true)
        val athlete = session.selectedAthleteId.value
        val current = generation
        return try {
            prepareEntry(entry, calendar, athlete, current)
        } catch (e: CancellationException) {
            throw e
        } catch (e: BrowserPendingWriteException) {
            refused(PENDING_CALENDAR_EDIT, current)
        } catch (e: Exception) {
            println("Calendar edit preparation failed: ${e::class.simpleName}")
            refused("Could not check or save this change. Check intervals.icu before trying again.", current)
        }
    }

    /** [prepare]'s checks: the record, the history and the method question, in the order the browser always asked them. */
    private suspend fun prepareEntry(
        entry: DayEntry,
        calendar: CalendarState,
        athlete: String,
        current: Int,
    ): CalendarEditPreparation {
        // A picked non-applied plan has no calendar events: its move edits only the folder workout, and it has no deletions.
        if (entry.notApplied) {
            if (entry.state != EntryState.PLANNED || entry.date < (calendar.today ?: entry.date)) return refused(null, current)
            val folderId = calendar.selectedFolderId ?: return refused(null, current)
            store.load(session.ownerId, setOf(PreferenceResources.plan("$folderId")))
            // A missing browser record is the move service's disabled NO_RECORD answer, not a gate error.
            return if (current == generation) ready(current) else refused(null, current)
        }
        val event = entry.event ?: return refused(null, current)
        if (selectedLoose) return prepareLooseSelection(calendar, athlete, current)
        val folderId = calendar.appliedPlanId ?: return refused(null, current)
        // Past, unlinked planned chips are read-only on every platform rather than a web-only error.
        val workout = entry.workout ?: return refused(null, current)
        if (
            entry.state != EntryState.PLANNED ||
            event.planFolderId != null &&
            event.planFolderId != folderId ||
            event.planWorkoutId != null &&
            event.planWorkoutId != workout.id
        ) {
            return refused(null, current)
        }
        if (current == generation) mutable.value = CalendarEditGateStatus(loading = true)
        val local = store.load(session.ownerId, setOf(PreferenceResources.plan("$folderId")))
        if (current != generation || session.selectedAthleteId.value != athlete) return refused(null, current)
        if (local?.preferences?.plans?.get("$folderId") == null) {
            return if (event.planFolderId != folderId || event.planWorkoutId != workout.id) {
                refused("This workout was changed outside RunningCoach on the web.", current)
            } else if (history.available(athlete, folderId)) {
                if (current == generation) mutable.value = CalendarEditGateStatus(needsHistory = true)
                refused(null, current)
            } else if (history.owned(folderId)) {
                if (current == generation) mutable.value = CalendarEditGateStatus(needsMethod = true, external = true)
                refused(null, current)
            } else {
                refused("Plan details are unavailable; this plan cannot yet be edited on the web.", current)
            }
        }
        if (local.preferences.plans["$folderId"]?.external == true) {
            when (val result = history.start(athlete, folderId)) {
                BrowserPlanHistoryResult.Started, BrowserPlanHistoryResult.Existing -> Unit
                BrowserPlanHistoryResult.Busy -> return refused(ANOTHER_CHANGE, current)
                is BrowserPlanHistoryResult.Refused -> return refused(result.message, current)
            }
        }
        if (current != generation || session.selectedAthleteId.value != athlete) return refused(null, current)
        return ready(current)
    }

    /** The loose entry's preparation: the applied plan's record and the athlete's own zone. */
    private suspend fun prepareLooseSelection(
        calendar: CalendarState,
        athlete: String,
        current: Int,
    ): CalendarEditPreparation {
        val folderId = calendar.appliedPlanId
        val resources = setOfNotNull(folderId?.let { PreferenceResources.plan("$it") }, PreferenceResources.athlete(athlete))
        val prefs = store.load(session.ownerId, resources)?.preferences
        if (current != generation || session.selectedAthleteId.value != athlete) return refused(null, current)
        if (prefs == null && folderId == null) {
            if (current == generation) mutable.value = CalendarEditGateStatus(needsHistory = true)
            return refused(null, current)
        }
        if (folderId != null && prefs?.plans?.get("$folderId") == null) {
            return refused("This workout isn't linked to this plan, or was changed outside RunningCoach on the web.", current)
        }
        val plan = session.verificationTrainingPlan(athlete)
        if (session.analysisAthleteToday(plan) == null) return refused(MoveCheck.NO_TIME_ZONE, current)
        return if (current == generation) ready(current) else refused(null, current)
    }

    override fun startHistory(): Job? {
        selected ?: return null
        val folderId = appliedPlanId
        if (folderId == null && !selectedLoose) return null
        if (!status.value.needsHistory || status.value.loading) return null
        val athlete = session.selectedAthleteId.value
        val epoch = session.selectionEpoch
        val current = generation
        mutable.value = CalendarEditGateStatus(loading = true)
        return scope
            .launch {
                try {
                    if (folderId == null && selectedLoose) {
                        val created =
                            session.writes.runOrBusy(athlete, false) {
                                val plan = session.verificationTrainingPlan(athlete)
                                val stale =
                                    current != generation ||
                                        session.selectedAthleteId.value != athlete ||
                                        session.selectionEpoch != epoch ||
                                        plan.trainingPlanId != null
                                if (stale) {
                                    false
                                } else {
                                    store.createAfterHistoryVerified(AppPreferences(ownerAthleteId = session.ownerId)) ||
                                        store.load(session.ownerId, setOf(PreferenceResources.athlete(athlete))) != null
                                }
                            }
                        if (current == generation) {
                            mutable.value =
                                if (!created) {
                                    CalendarEditGateStatus(error = "The plan or browser history changed. Refresh and try again.")
                                } else {
                                    CalendarEditGateStatus()
                                }
                        }
                        return@launch
                    }
                    when (val result = history.start(athlete, folderId!!, externalMethod)) {
                        BrowserPlanHistoryResult.Started, BrowserPlanHistoryResult.Existing ->
                            if (current == generation && athlete == session.selectedAthleteId.value) {
                                mutable.value = CalendarEditGateStatus()
                            }
                        BrowserPlanHistoryResult.Busy ->
                            if (current == generation) mutable.value = CalendarEditGateStatus(error = ANOTHER_CHANGE)
                        is BrowserPlanHistoryResult.Refused ->
                            if (current == generation) mutable.value = CalendarEditGateStatus(error = result.message)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: BrowserPendingWriteException) {
                    if (current == generation) mutable.value = CalendarEditGateStatus(error = PENDING_CALENDAR_EDIT)
                } catch (e: Exception) {
                    println("Calendar edit preparation failed: ${e::class.simpleName}")
                    if (current == generation) {
                        mutable.value =
                            CalendarEditGateStatus(error = "Could not check or save this change. Check intervals.icu before trying again.")
                    }
                }
            }
    }

    override fun chooseMethod(method: MethodId) {
        if (!status.value.needsMethod || status.value.loading) return
        externalMethod = method
        mutable.value = CalendarEditGateStatus(needsHistory = true, external = true)
    }

    /** Whether the entry is a calendar workout that is not part of a plan, as the browser has always read it. */
    private fun isLoose(
        entry: DayEntry,
        calendar: CalendarState,
    ): Boolean {
        val event = entry.event ?: return false
        val today = calendar.today ?: return false
        return entry.state == EntryState.PLANNED &&
            !entry.notApplied &&
            entry.workout == null &&
            entry.date >= today &&
            CalendarWorkouts.isLoose(event, emptySet())
    }

    private fun ready(current: Int): CalendarEditPreparation {
        if (current == generation) mutable.value = CalendarEditGateStatus()
        return CalendarEditPreparation.Ready
    }

    private fun refused(
        message: String?,
        current: Int,
    ): CalendarEditPreparation {
        if (current == generation) {
            val status = mutable.value
            mutable.value =
                when {
                    message != null -> CalendarEditGateStatus(error = message)
                    !status.needsHistory && !status.needsMethod && status.loading -> CalendarEditGateStatus()
                    else -> status
                }
        }
        return CalendarEditPreparation.Refused(message.orEmpty())
    }

    override fun reset() {
        generation++
        selected = null
        selectedLoose = false
        externalMethod = null
        appliedPlanId = null
        mutable.value = CalendarEditGateStatus()
    }

    private companion object {
        const val ANOTHER_CHANGE = "Another change is in progress."
    }
}
