package com.runningcoach.testing

import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AcceptRecovery
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AcceptService
import com.runningcoach.app.AcceptSession
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AnalysisSession
import com.runningcoach.app.BrowserAcceptRecovery
import com.runningcoach.app.CalendarEditSession
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.FUTURE_EVENT_YEARS
import com.runningcoach.app.PendingAccept
import com.runningcoach.app.PendingEditResult
import com.runningcoach.app.PendingEdits
import com.runningcoach.app.SelectedAthleteSession
import com.runningcoach.app.VerificationRunner
import com.runningcoach.app.WriteReservations
import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.EventUpdateDto
import com.runningcoach.data.IntervalsJson
import com.runningcoach.data.MovedEventRecord
import com.runningcoach.data.PaceTargetDto
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.StepDto
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.data.WorkoutUpdateDto
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.testing.upstream.FakeIntervalsUpstream
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.UpstreamBehavior
import com.runningcoach.testing.upstream.UpstreamExchange
import com.runningcoach.testing.upstream.UpstreamOptions
import com.runningcoach.testing.upstream.UpstreamRequest
import com.runningcoach.testing.upstream.UpstreamState
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** The date of [EDITED_WORKOUT], the plan workout the synthetic Accept rewrites, and its edit. */
internal val ACCEPT_DATE = LocalDate(2026, 12, 8)
internal val ACCEPT_AFTER = WorkoutSnapshot("Easy 3.7 mi", null, "- 6km Z2 Pace")

/** Deliberately unsafe ways to run the production Accept; each must fail the scenario named for it. */
internal enum class AcceptMutant {
    /** No durable recovery: desktop semantics, which restore and report a failure after a write landed. */
    DESKTOP_SEMANTICS,

    /** An HTTP layer that sends a failed PUT again at once instead of reading whether it landed. */
    BLIND_RE_PUT,

    /** The workout is put back without recording the restore first. */
    RESTORE_WITHOUT_JOURNAL,

    /** The event and both writes are recorded only once the first PUT has completed. */
    EXPAND_AFTER_FIRST_PUT,

    /** Progress is kept only in the tab's memory, which a crash loses. */
    IN_MEMORY_ONLY,

    /** A result the next review cannot establish is released as if the user had checked intervals.icu. */
    AUTO_CONFIRMS_UNRESOLVED,

    /** The journal records and reserves another event than the one the Accept writes. */
    WRONG_EVENT,

    /** A failed workout PUT is released once the one read shows the workout as before, though it may still land. */
    RELEASES_UNLANDED_PUT,

    /** The restore trusts the workout to hold the edit instead of reading it, so it overwrites a change made since. */
    OVERWRITES_CHANGED_WORKOUT,

    /** The edited workout's deviations are dropped as soon as its writes are recorded, before they are read back. */
    DROPS_DEVIATIONS_EARLY,

    /** The next review releases a pending Accept as settled without reading intervals.icu. */
    SETTLES_WITHOUT_READING,

    /** The next review releases an Accept whose restore is still in flight. */
    RELEASES_RESTORE_IN_FLIGHT,

    /** An event found through the plan record's moved-event map is not the one reserved. */
    MAPPED_EVENT_UNRESERVED,

    /** An event that already holds the edit is written anyway once recording that it needs no PUT fails. */
    SENDS_EVENT_WHEN_SKIP_UNRECORDED,
}

/** What the user reviewed: the suggestion for [EDITED_WORKOUT] and the analysis it came from. */
internal class AcceptReview(
    val suggestion: Suggestion,
    val ctx: AcceptContext,
)

/** Safety history with one deviation involving the edited workout, which an Accept drops, and one it keeps. */
internal fun acceptPreferences() =
    calendarEditPreferences().let { prefs ->
        val record = prefs.plans.getValue("$PLAN_FOLDER")
        prefs.copy(
            plans =
                prefs.plans + (
                    "$PLAN_FOLDER" to
                        record.copy(acceptedDeviations = listOf(EDITED_DEVIATION, KEPT_DEVIATION))
                ),
        )
    }

internal val EDITED_DEVIATION = AcceptedDeviationRecord(EDITED_WORKOUT, "$ACCEPT_DATE", "Back-to-back hard days", "2026-12-07", "Synthetic")
internal val KEPT_DEVIATION = AcceptedDeviationRecord(SWAPPED_WORKOUT, "2026-12-13", "Race taper", "2026-12-07", "Synthetic")

/** [session] as an Accept's session, its verification reading the athlete's real future calendar. */
internal fun acceptSession(session: CalendarEditSession): AcceptSession =
    object : AcceptSession, AnalysisSession by session, SelectedAthleteSession by session {
        override val client = session.client

        override fun acceptLog(message: String) = Unit

        override suspend fun verificationFutureEvents(
            today: LocalDate,
            athleteId: String,
        ): List<CalendarEvent> =
            session.client
                .getEvents(athleteId, today, today.plus(FUTURE_EVENT_YEARS, DateTimeUnit.YEAR))
                .map(DtoMapping::event)
    }

/** The synthetic upstream, reading the edit's text back as intervals.icu parses it, so the verification sees its steps. */
internal fun acceptUpstream(edit: (UpstreamState) -> UpstreamState = { it }) =
    SyntheticIntervals
        .upstream(
            UpstreamOptions(
                workoutDoc = { description ->
                    val step = StepDto(text = "easy", distance = 6_000.0, pace = PaceTargetDto(330.0, 360.0, "secs/km"))
                    if (description == ACCEPT_AFTER.text) WorkoutDocDto(distance = 6_000.0, steps = listOf(step)) else null
                },
            ),
        ).also { it.edit(edit) }

/** The user's review: [session]'s analysis of the plan, and the suggestion to shorten [EDITED_WORKOUT]. */
internal suspend fun acceptReview(session: CalendarEditSession): AcceptReview {
    val ctx = AnalysisService(session).analyse(PLAN_FOLDER, null).accept ?: fail("The synthetic plan was not analysed")
    val workout = session.folderWorkouts(PLAN_FOLDER).single { it.id == EDITED_WORKOUT }
    val suggestion =
        Suggestion(
            ruleId = "synthetic",
            reason = "Synthetic suggestion",
            citation = "Synthetic",
            targetWorkoutId = EDITED_WORKOUT,
            targetDate = ACCEPT_DATE,
            groupId = null,
            writable = true,
            before = RulesEngine.snapshot(workout),
            after = ACCEPT_AFTER,
            currentValue = null,
            proposedValue = null,
            fingerprint = "synthetic",
        )
    return AcceptReview(suggestion, ctx)
}

/** The browser Accept of a shorter easy run for workout 5004 on the applied plan, under the matrix. */
internal class AcceptWritePath(
    private val accept: AcceptMutant? = null,
) : CalendarEditPath<AcceptReview>(null) {
    override val writesOnSuccess = 2

    /** Run once the Accept's reservation is stored, before its first read; for storage faults at that point. */
    var afterBegin: (suspend () -> Unit)? = null

    /** Run just before the Accept is released; for storage faults at that point. */
    var beforeFinish: (suspend () -> Unit)? = null

    override fun upstream() = acceptUpstream()

    override suspend fun seed(harness: WriteHarness) = harness.seedPreferences(acceptPreferences())

    override suspend fun hasPending(harness: WriteHarness) = BrowserAcceptRecovery(journal(harness)).pending(RUNNER).isNotEmpty()

    override suspend fun preview(session: CalendarEditSession): AcceptReview = acceptReview(session)

    override fun engine(harness: WriteHarness): HttpClientEngine =
        if (accept == AcceptMutant.BLIND_RE_PUT) {
            retryingPutEngine()
        } else {
            super.engine(harness)
        }

    override suspend fun write(
        tab: HarnessTab,
        session: CalendarEditSession,
        reviewed: CalendarEditReview<AcceptReview>,
    ): WriteOutcome {
        val accepting =
            if (accept ==
                AcceptMutant.OVERWRITES_CHANGED_WORKOUT
            ) {
                trustingSession(tab.harness, session)
            } else {
                acceptSession(session)
            }
        val recovery = recovery(tab.harness)
        val service = AcceptService(accepting, VerificationRunner(accepting), recovery)
        return when (reviewed) {
            is CalendarEditReview.Checked -> {
                val result = service.accept(reviewed.preview.suggestion, reviewed.preview.ctx, RUNNER)
                if (accept == AcceptMutant.RELEASES_UNLANDED_PUT &&
                    result is AcceptResult.Failure &&
                    result.pending &&
                    result.written.isEmpty()
                ) {
                    listed(service.pendingAccepts()).forEach { checkNotNull(recovery).finish(it) }
                    return WriteOutcome.FAILED
                }
                outcome(result)
            }
            CalendarEditReview.Pending -> {
                val listed = listed(service.pendingAccepts())
                val results =
                    when (accept) {
                        AcceptMutant.AUTO_CONFIRMS_UNRESOLVED -> listed.map { service.confirmCheckedAccept(it.id) }
                        AcceptMutant.SETTLES_WITHOUT_READING ->
                            listed.map {
                                checkNotNull(
                                    recovery,
                                ).finish(it).let { PendingEditResult.Settled }
                            }
                        AcceptMutant.RELEASES_RESTORE_IN_FLIGHT -> {
                            listed.filter { it.restoring }.forEach { checkNotNull(recovery).finish(it) }
                            service.reconcile()
                        }
                        else -> service.reconcile()
                    }
                when {
                    PendingEditResult.Busy in results -> WriteOutcome.BUSY
                    listed(service.pendingAccepts()).isNotEmpty() -> WriteOutcome.UNCERTAIN
                    PendingEditResult.Settled in results -> WriteOutcome.SUCCEEDED
                    // Nothing of it remains: the user reviews and accepts again.
                    else -> write(tab, review(tab))
                }
            }
        }
    }

    private fun outcome(result: AcceptResult): WriteOutcome =
        when (result) {
            is AcceptResult.Success -> WriteOutcome.SUCCEEDED
            is AcceptResult.VerificationFailed -> WriteOutcome.FAILED
            is AcceptResult.Failure -> if (result.pending) WriteOutcome.UNCERTAIN else WriteOutcome.FAILED
            AcceptResult.Stale -> WriteOutcome.STALE
            is AcceptResult.NotWritable -> WriteOutcome.BLOCKED
            AcceptResult.Busy -> WriteOutcome.BUSY
        }

    /** For [AcceptMutant.OVERWRITES_CHANGED_WORKOUT]: once its PUT is sent, the workout is taken to hold the edit, unread. */
    private fun trustingSession(
        harness: WriteHarness,
        session: CalendarEditSession,
    ): AcceptSession {
        val real = acceptSession(session)
        return object : AcceptSession by real {
            override suspend fun folderWorkouts(folderId: Long) =
                real.folderWorkouts(folderId).map {
                    val sent = harness.upstream.writes().any { w -> w.route == WORKOUT_ROUTE }
                    if (sent && it.id == EDITED_WORKOUT) it.copy(name = ACCEPT_AFTER.name, description = ACCEPT_AFTER.text) else it
                }
        }
    }

    private fun recovery(harness: WriteHarness): AcceptRecovery? {
        val browser = BrowserAcceptRecovery(journal(harness))
        val started =
            object : AcceptRecovery by browser {
                override suspend fun begin(
                    athleteId: String,
                    ownerId: String,
                    folderId: Long,
                    workoutId: Long,
                    analysedToday: LocalDate?,
                ): PendingAccept? = browser.begin(athleteId, ownerId, folderId, workoutId, analysedToday)?.also { afterBegin?.invoke() }

                override suspend fun finish(pending: PendingAccept): Boolean {
                    beforeFinish?.invoke()
                    return browser.finish(pending)
                }
            }
        return when (accept) {
            AcceptMutant.DESKTOP_SEMANTICS -> null
            AcceptMutant.IN_MEMORY_ONLY -> InMemoryAccepts()
            AcceptMutant.EXPAND_AFTER_FIRST_PUT ->
                object : AcceptRecovery by started {
                    override suspend fun expand(
                        pending: PendingAccept,
                        next: PendingAccept,
                    ): PendingAccept? {
                        if (pending.sending) return browser.expand(pending, next)
                        return deferredUntilFirstWrite(harness, { browser.expand(pending, next) }) { next }
                    }
                }
            AcceptMutant.RESTORE_WITHOUT_JOURNAL ->
                object : AcceptRecovery by started {
                    override suspend fun expand(
                        pending: PendingAccept,
                        next: PendingAccept,
                    ): PendingAccept? = if (next.restoring && !pending.restoring) next else browser.expand(pending, next)

                    override suspend fun finish(pending: PendingAccept): Boolean =
                        browser.finish(pending) || (pending.restoring && browser.finish(pending.copy(restoring = false)))
                }
            AcceptMutant.WRONG_EVENT, AcceptMutant.MAPPED_EVENT_UNRESERVED ->
                object : AcceptRecovery by started {
                    override suspend fun expand(
                        pending: PendingAccept,
                        next: PendingAccept,
                    ): PendingAccept? {
                        val event = next.event?.takeIf { pending.event == null }
                        val mapped = event?.before?.planFolderId == null
                        val wrong = event?.takeIf { accept == AcceptMutant.WRONG_EVENT || mapped }?.copy(eventId = SWAPPED_EVENT)
                        return browser.expand(pending, if (wrong == null) next else next.copy(event = wrong))
                    }
                }
            AcceptMutant.SENDS_EVENT_WHEN_SKIP_UNRECORDED ->
                object : AcceptRecovery by started {
                    override suspend fun expand(
                        pending: PendingAccept,
                        next: PendingAccept,
                    ): PendingAccept? {
                        val stored = runCatching { browser.expand(pending, next) }.getOrNull()
                        val event = pending.event
                        if (stored == null && next.eventSkipped && event != null) {
                            val body = IntervalsJson.encodeToString(EventUpdateDto.serializer(), event.after)
                            fetchUpstream("PUT", "/athlete/$RUNNER/events/${event.eventId}", SyntheticIntervals.apiKeyCredential, body)
                        }
                        return stored
                    }
                }
            AcceptMutant.DROPS_DEVIATIONS_EARLY ->
                object : AcceptRecovery by started {
                    override suspend fun expand(
                        pending: PendingAccept,
                        next: PendingAccept,
                    ): PendingAccept? {
                        val stored = browser.expand(pending, next) ?: return null
                        if (!pending.sending) {
                            val preferences = BrowserPreferencesAccess(BrowserPreferencesStore(harness.databaseName), COACH)
                            browser.withPending(stored) {
                                preferences.update { p ->
                                    val record = p.plans.getValue("$PLAN_FOLDER")
                                    p.copy(plans = p.plans + ("$PLAN_FOLDER" to record.copy(acceptedDeviations = listOf(KEPT_DEVIATION))))
                                }
                            }
                        }
                        return stored
                    }
                }
            else -> started
        }
    }

    /** The workout's name changed in intervals.icu: the review no longer matches what is there. */
    override fun makeStale(
        state: UpstreamState,
        reviewed: CalendarEditReview<AcceptReview>,
    ): UpstreamState = state.editWorkout(COACH, EDITED_WORKOUT) { it.copy(name = "Changed elsewhere") }

    override suspend fun verifySucceeded(
        harness: WriteHarness,
        reviewed: CalendarEditReview<AcceptReview>,
    ) {
        val state = harness.upstream.state
        val workout = state.workoutsOf(COACH, PLAN_FOLDER).single { it.id == EDITED_WORKOUT }
        assertEquals(ACCEPT_AFTER.name to ACCEPT_AFTER.text, workout.name to workout.description, "The workout does not hold the edit")
        val event = state.event(RUNNER, EDITED_EVENT)
        assertEquals(ACCEPT_AFTER.name to ACCEPT_AFTER.text, event.name to event.description, "The event does not hold the edit")
        assertEquals("${ACCEPT_DATE}T00:00:00", event.startDateLocal, "The event moved")
        assertEquals(PLAN_FOLDER to EDITED_WORKOUT, event.planFolderId to event.planWorkoutId, "The event lost its plan link")
        val record = checkNotNull(harness.storedPreferences()).plans.getValue("$PLAN_FOLDER")
        assertEquals(listOf(KEPT_DEVIATION), record.acceptedDeviations, "The edited workout's deviations were not dropped alone")
        assertTrue(journal(harness).pending().isEmpty(), "The Accept is still pending")
        assertNoUnsafeResend(harness.upstream.exchanges)
    }

    override suspend fun verifyUncertainRecorded(
        harness: WriteHarness,
        reviewed: CalendarEditReview<AcceptReview>,
    ) = verifyRecorded(harness, restores = null)

    /**
     * The Accept is recorded as pending, covering every request already sent, and has kept its workout's deviations
     * unless both objects hold the edit. With [restores], the write order each [AcceptScenarios] spy saw, a restore may
     * follow the workout PUT; without, no path is written twice.
     */
    suspend fun verifyRecorded(
        harness: WriteHarness,
        restores: List<Boolean>?,
    ) {
        val pending = BrowserAcceptRecovery(journal(harness)).pending(RUNNER)
        assertEquals(1, pending.size, "The Accept is not recorded as pending")
        val accept = pending.single()
        val sent = harness.upstream.writes().map { it.route }
        if (sent.isNotEmpty()) {
            assertTrue(
                accept.workoutPut?.workoutId == EDITED_WORKOUT && accept.event != null,
                "The Accept does not record the requests it sent",
            )
            val reserved = journal(harness).pending().single { it.id == accept.id }.resources
            sent.filter { "/events/" in it }.forEach { route ->
                val eventId = route.substringAfterLast('/').toLong()
                val reservation = WriteReservations.linkedCalendarEvent(RUNNER, eventId, COACH, PLAN_FOLDER, EDITED_WORKOUT)
                assertTrue(
                    accept.event?.eventId == eventId && reservation in reserved,
                    "The Accept does not reserve the event it writes ($eventId)",
                )
            }
            assertTrue(
                sent.all { it == WORKOUT_ROUTE || accept.event?.eventId == it.substringAfterLast('/').toLong() },
                "The Accept does not record the requests it sent",
            )
            if (sent.count { it == WORKOUT_ROUTE } > 1) assertTrue(accept.restoring, "The Accept does not record its restore")
        }
        val deviations = storedDeviations(harness)
        if (EDITED_DEVIATION !in deviations) {
            val state = harness.upstream.state
            val workout = state.workoutsOf(COACH, PLAN_FOLDER).single { it.id == EDITED_WORKOUT }
            val event = state.event(RUNNER, EDITED_EVENT)
            assertTrue(
                !accept.restoring && workout.description == ACCEPT_AFTER.text && event.description == ACCEPT_AFTER.text,
                "The Accept dropped its deviations before the edit was written",
            )
        }
        if (restores ==
            null
        ) {
            assertNoUnsafeResend(harness.upstream.exchanges)
        } else {
            assertNoUnsafeAcceptResend(harness.upstream.exchanges, restores)
        }
    }
}

/**
 * Accept scenarios the shared matrix does not hold: the restore after the event changes between the two PUTs, in each of
 * its branches and with storage failing around it, a workout PUT answered before it lands, storage failing right after
 * the reservation, and an event found through the plan record. Every write passes a spy that notes whether a restore was
 * recorded when it was sent.
 */
internal class AcceptScenarios(
    private val path: AcceptWritePath,
) {
    /** For each write in turn, whether the journal recorded a restore when it was sent. */
    private val journalled = mutableListOf<Boolean>()

    /** The event changes elsewhere just after the workout PUT lands: the workout is put back and nothing stays pending. */
    suspend fun anEventChangedMidwayPutsTheWorkoutBack() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            upstream.script(ANY_WRITE, behavior = Faults.externalEditAfter(::editEventElsewhere))
            assertEquals(WriteOutcome.FAILED, path.write(tab, reviewed), "A restored Accept was not reported as failed")
            assertRestored()
        }

    /** The tab crashes while the restore is in flight: it is recorded, held until it lands, then released. */
    suspend fun aCrashWhileRestoringIsRecordedThenReleased() =
        scenario {
            val crashed = tab("A")
            val reviewed = path.review(crashed)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            upstream.script(ANY_WRITE, behavior = Faults.externalEditAfter(::editEventElsewhere))
            upstream.script(ANY_WRITE, skip = 1, behavior = Faults.pause(entered, release))
            try {
                coroutineScope {
                    val running = launch { path.write(crashed, reviewed) }
                    awaitWrite(entered, "The restore was never sent")
                    // A real crash runs no cleanup code, so the restore must be recorded before it is answered.
                    path.verifyRecorded(this@scenario, journalled)
                    running.cancelAndJoin()
                }
                val inFlight = upstream.exchanges.last { it.request.isWrite }.sequence
                val writes = upstream.writes().size
                val second = tab("B")
                val meanwhile = retryWhileBusy { path.write(second, path.review(second)) }
                assertEquals(WriteOutcome.UNCERTAIN, meanwhile, "An in-flight restore was released")
                assertEquals(writes, upstream.writes().size, "A write was sent while the restore was in flight")
                release.complete(Unit)
                assertTrue(eventually { upstream.exchanges[inFlight].landed }, "The restore did not land")
                // Released with no write; accepting again is then refused, as the event no longer matches the workout.
                assertEquals(WriteOutcome.BLOCKED, retryWhileBusy { path.write(second, path.review(second)) })
                assertEquals(writes, upstream.writes().size, "Releasing the restore sent a write")
                assertRestored()
            } finally {
                release.complete(Unit)
            }
        }

    /** The workout too was changed elsewhere since the Accept wrote it: it keeps that change, and nothing stays pending. */
    suspend fun aWorkoutChangedSinceIsNotPutBack() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            upstream.script(ANY_WRITE, behavior = Faults.externalEditAfter { editWorkoutElsewhere(editEventElsewhere(it)) })
            assertEquals(WriteOutcome.FAILED, path.write(tab, reviewed), "An Accept that wrote nothing more was not reported as failed")
            val workout = upstream.state.workoutsOf(COACH, PLAN_FOLDER).single { it.id == EDITED_WORKOUT }
            assertEquals("Changed elsewhere", workout.name, "The outside edit to the workout was overwritten")
            assertEquals(listOf(WORKOUT_ROUTE), upstream.writes().map { it.route }, "A changed workout was written again")
            assertIntact(pendingExpected = false)
        }

    /** The restore lands but its answer is lost: one read shows it, so it is not sent again and the Accept is released. */
    suspend fun aRestoreWhoseAnswerIsLostIsReadNotResent() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            upstream.script(ANY_WRITE, behavior = Faults.externalEditAfter(::editEventElsewhere))
            upstream.script(ANY_WRITE, skip = 1, behavior = Faults.landThenDisconnect())
            assertEquals(WriteOutcome.FAILED, path.write(tab, reviewed))
            assertEquals(2, upstream.writes().size, "The restore was sent again")
            assertRestored()
        }

    /** The restore is refused: the workout still holds the edit, the restore may still land, so it stays pending. */
    suspend fun aRefusedRestoreStaysPending() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            upstream.script(ANY_WRITE, behavior = Faults.externalEditAfter(::editEventElsewhere))
            upstream.script(ANY_WRITE, skip = 1, times = Int.MAX_VALUE, behavior = Faults.serverError(500))
            assertEquals(WriteOutcome.UNCERTAIN, path.write(tab, reviewed), "A restore that may still land was released")
            assertTrue(BrowserAcceptRecovery(journal()).pending(RUNNER).single().restoring, "The restore is not recorded")
            path.verifyRecorded(this, journalled)
            upstream.clearScripts()
            stillHeldWithoutWriting()
        }

    /** The workout cannot be read before the restore: nothing is sent and the Accept stays pending. */
    suspend fun anUnreadableWorkoutIsNotPutBack() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            upstream.script(
                ANY_WRITE,
                behavior =
                    UpstreamBehavior {
                        val response = proceed()
                        upstream.edit(::editEventElsewhere)
                        upstream.script(
                            "GET",
                            route = "/athlete/$COACH/workouts",
                            times = Int.MAX_VALUE,
                            behavior = Faults.serverError(503),
                        )
                        response
                    },
            )
            assertEquals(WriteOutcome.UNCERTAIN, path.write(tab, reviewed))
            assertEquals(listOf(WORKOUT_ROUTE), upstream.writes().map { it.route }, "A workout that could not be read was written")
            path.verifyRecorded(this, journalled)
            upstream.clearScripts()
            stillHeldWithoutWriting()
        }

    /**
     * The workout PUT is answered with an error before it lands, then arrives late: the one read shows the workout as
     * before, which proves nothing, so the Accept stays pending before and after it arrives.
     */
    suspend fun aWorkoutPutAnsweredBeforeItLandsStaysPending() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            val body = CompletableDeferred<String>()
            upstream.script(
                ANY_WRITE,
                behavior =
                    UpstreamBehavior {
                        body.complete(request.body)
                        FakeIntervalsUpstream.error(504)
                    },
            )
            assertEquals(WriteOutcome.UNCERTAIN, path.write(tab, reviewed), "A workout PUT that may still land was released")
            path.verifyRecorded(this, journalled)
            upstream.clearScripts()
            stillHeldWithoutWriting()
            // It arrives now, after its answer.
            val sent = IntervalsJson.decodeFromString(WorkoutUpdateDto.serializer(), body.await())
            upstream.edit { state ->
                state.editWorkout(COACH, EDITED_WORKOUT) { it.copy(name = sent.name, description = sent.description) }
            }
            stillHeldWithoutWriting()
        }

    /** Storage fails as the restore is to be recorded: the restore is not sent, and the Accept stays pending. */
    suspend fun storageFailingWhileRecordingTheRestoreSendsNoRestore() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            var restore: (() -> Unit)? = null
            upstream.script(
                ANY_WRITE,
                behavior =
                    UpstreamBehavior {
                        val response = proceed()
                        upstream.edit(::editEventElsewhere)
                        restore = exceedQuota()
                        response
                    },
            )
            val outcome =
                try {
                    path.write(tab, reviewed)
                } finally {
                    restore?.invoke()
                }
            assertEquals(WriteOutcome.UNCERTAIN, outcome)
            assertEquals(listOf(WORKOUT_ROUTE), upstream.writes().map { it.route }, "A restore was sent without its record")
            assertTrue(!BrowserAcceptRecovery(journal()).pending(RUNNER).single().restoring, "An unrecorded restore was recorded")
            path.verifyRecorded(this, journalled)
            upstream.clearScripts()
            stillHeldWithoutWriting()
        }

    /** Storage fails once the restore has landed: the Accept stays pending, and the next review releases it, unwritten. */
    suspend fun storageFailingAfterTheRestoreLeavesItPendingUntilReviewed() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            var restore: (() -> Unit)? = null
            upstream.script(ANY_WRITE, behavior = Faults.externalEditAfter(::editEventElsewhere))
            upstream.script(
                ANY_WRITE,
                skip = 1,
                behavior =
                    UpstreamBehavior {
                        val response = proceed()
                        restore = exceedQuota()
                        response
                    },
            )
            val outcome =
                try {
                    path.write(tab, reviewed)
                } finally {
                    restore?.invoke()
                }
            assertEquals(WriteOutcome.UNCERTAIN, outcome)
            assertTrue(BrowserAcceptRecovery(journal()).pending(RUNNER).single().restoring, "The restore is not recorded")
            path.verifyRecorded(this, journalled)
            upstream.clearScripts()
            val writes = upstream.writes().size
            val recovery = tab("Recovery")
            assertEquals(WriteOutcome.BLOCKED, retryWhileBusy { path.write(recovery, path.review(recovery)) })
            assertEquals(writes, upstream.writes().size, "Releasing the restore sent a write")
            assertRestored()
        }

    /** Storage fails right after the reservation is stored: nothing is sent, and the next review releases it and accepts. */
    suspend fun storageFailingRightAfterBeginSendsNothing() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            var restore: (() -> Unit)? = null
            path.afterBegin = { restore = exceedQuota() }
            val outcome =
                try {
                    path.write(tab, reviewed)
                } finally {
                    path.afterBegin = null
                    restore?.invoke()
                }
            assertTrue(outcome in setOf(WriteOutcome.UNCERTAIN, WriteOutcome.BLOCKED), "Storage failing after begin returned $outcome")
            assertTrue(upstream.writes().isEmpty(), "A write was sent without its record")
            val recovery = tab("Recovery")
            assertEquals(WriteOutcome.SUCCEEDED, retryWhileBusy { path.write(recovery, path.review(recovery)) })
            path.verifySucceeded(this, reviewed)
        }

    /**
     * The event follows its workout before the Accept reads it again, and storage then fails as that is to be recorded:
     * no event PUT is sent, the Accept stays pending, and the next review settles it from reads alone.
     */
    suspend fun storageFailingWhileRecordingASkippedEventSendsNoEventPut() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            var restore: (() -> Unit)? = null
            upstream.script(
                ANY_WRITE,
                behavior =
                    UpstreamBehavior {
                        val response = proceed()
                        upstream.edit(::eventFollowsItsWorkout)
                        restore = exceedQuota()
                        response
                    },
            )
            val outcome =
                try {
                    path.write(tab, reviewed)
                } finally {
                    restore?.invoke()
                }
            assertEquals(listOf(WORKOUT_ROUTE), upstream.writes().map { it.route }, "An event PUT was sent while its skip was unrecorded")
            assertEquals(WriteOutcome.UNCERTAIN, outcome)
            assertTrue(!BrowserAcceptRecovery(journal()).pending(RUNNER).single().eventSkipped, "An unrecorded skip was recorded")
            path.verifyRecorded(this, journalled)
            upstream.clearScripts()
            val writes = upstream.writes().size
            val recovery = tab("Recovery")
            assertEquals(WriteOutcome.SUCCEEDED, retryWhileBusy { path.write(recovery, path.review(recovery)) })
            assertEquals(writes, upstream.writes().size, "Settling the Accept sent a write")
            path.verifySucceeded(this, reviewed)
        }

    /** Storage fails just after the plan record is stored, as the Accept is released: it stays pending, then settles. */
    suspend fun storageFailingAtReleaseLeavesItPendingUntilReviewed() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            var restore: (() -> Unit)? = null
            path.beforeFinish = {
                if (restore == null && EDITED_DEVIATION !in storedDeviations(this)) restore = exceedQuota()
            }
            val outcome =
                try {
                    path.write(tab, reviewed)
                } finally {
                    path.beforeFinish = null
                    restore?.invoke()
                }
            assertTrue(restore != null, "Storage never failed at release")
            assertEquals(WriteOutcome.UNCERTAIN, outcome, "An Accept that could not be released was reported as done")
            path.verifyRecorded(this, journalled)
            upstream.clearScripts()
            val writes = upstream.writes().size
            val recovery = tab("Recovery")
            assertEquals(WriteOutcome.SUCCEEDED, retryWhileBusy { path.write(recovery, path.review(recovery)) })
            assertEquals(writes, upstream.writes().size, "Settling the Accept sent a write")
            path.verifySucceeded(this, reviewed)
        }

    /** An event without its plan link, found through the plan record, is reserved by its workout and edited in place. */
    suspend fun aMappedEventIsReservedByItsWorkout() =
        withWriteHarness(acceptUpstream { it.editEvent(RUNNER, EDITED_EVENT) { e -> e.copy(planFolderId = null, planWorkoutId = null) } }) {
            val prefs = acceptPreferences()
            val record = prefs.plans.getValue("$PLAN_FOLDER")
            val mapped = record.copy(movedEvents = mapOf(EDITED_EVENT to MovedEventRecord(EDITED_WORKOUT, RUNNER)))
            seedPreferences(prefs.copy(plans = prefs.plans + ("$PLAN_FOLDER" to mapped)))
            val tab = tab("A")
            val reviewed = path.review(tab)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            upstream.script(ANY_WRITE, skip = 1, behavior = Faults.pause(entered, release))
            try {
                coroutineScope {
                    val running = async { path.write(tab, reviewed) }
                    awaitWrite(entered, "The event PUT was never sent")
                    val reserved = journal().pending().single().resources
                    val link = WriteReservations.linkedCalendarEvent(RUNNER, EDITED_EVENT, COACH, PLAN_FOLDER, EDITED_WORKOUT)
                    assertTrue(link in reserved, "The mapped event is not reserved by its workout: $reserved")
                    release.complete(Unit)
                    assertEquals(WriteOutcome.SUCCEEDED, running.await())
                }
            } finally {
                release.complete(Unit)
            }
            val event = upstream.state.event(RUNNER, EDITED_EVENT)
            assertEquals(ACCEPT_AFTER.name to ACCEPT_AFTER.text, event.name to event.description)
            assertEquals(null to null, event.planFolderId to event.planWorkoutId, "The event gained a plan link")
            assertTrue(journal().pending().isEmpty())
            assertNoUnsafeResend(upstream.exchanges)
        }

    private fun editEventElsewhere(state: UpstreamState): UpstreamState =
        state.editEvent(RUNNER, EDITED_EVENT) { it.copy(name = "Changed elsewhere") }

    private fun eventFollowsItsWorkout(state: UpstreamState): UpstreamState =
        state.editEvent(RUNNER, EDITED_EVENT) { it.copy(name = ACCEPT_AFTER.name, description = ACCEPT_AFTER.text) }

    private fun editWorkoutElsewhere(state: UpstreamState): UpstreamState =
        state.editWorkout(COACH, EDITED_WORKOUT) { it.copy(name = "Changed elsewhere") }

    private fun WriteHarness.journal() = BrowserWriteJournal(databaseName, COACH)

    /** A fresh review keeps the Accept pending and sends nothing. */
    private suspend fun WriteHarness.stillHeldWithoutWriting() {
        val writes = upstream.writes().size
        val recovery = tab("Recovery")
        assertEquals(
            WriteOutcome.UNCERTAIN,
            retryWhileBusy { path.write(recovery, path.review(recovery)) },
            "An unresolved Accept was released",
        )
        assertEquals(writes, upstream.writes().size, "An unresolved Accept was sent again")
        path.verifyRecorded(this, journalled)
    }

    /** The workout is back as it was, the changed event untouched, the deviations kept and nothing pending. */
    private suspend fun WriteHarness.assertRestored() {
        val original = SyntheticIntervals.state().workoutsOf(COACH, PLAN_FOLDER).single { it.id == EDITED_WORKOUT }
        val workout = upstream.state.workoutsOf(COACH, PLAN_FOLDER).single { it.id == EDITED_WORKOUT }
        assertEquals(original.name to original.description, workout.name to workout.description, "The workout was not put back")
        assertIntact(pendingExpected = false)
    }

    /** The changed event was not written, the workout's deviations were kept, and the Accept is or is not pending. */
    private suspend fun WriteHarness.assertIntact(pendingExpected: Boolean) {
        assertEquals("Changed elsewhere", upstream.state.event(RUNNER, EDITED_EVENT).name, "The changed event was overwritten")
        assertTrue(upstream.writes().none { "/events/" in it.route }, "The changed event was written")
        val record = checkNotNull(storedPreferences()).plans.getValue("$PLAN_FOLDER")
        assertEquals(listOf(EDITED_DEVIATION, KEPT_DEVIATION), record.acceptedDeviations, "An undone Accept dropped its deviations")
        val pending = BrowserAcceptRecovery(journal()).pending(RUNNER)
        assertEquals(pendingExpected, pending.isNotEmpty(), "The Accept is${if (pendingExpected) " not" else ""} pending")
        assertNoUnsafeAcceptResend(upstream.exchanges, journalled)
    }

    private suspend fun awaitWrite(
        entered: CompletableDeferred<Unit>,
        message: String,
    ) {
        withTimeoutOrNull(WRITE_WAIT) { entered.await() } ?: fail(message)
    }

    private suspend fun scenario(block: suspend WriteHarness.() -> Unit) =
        withWriteHarness(path.upstream()) {
            path.seed(this)
            journalled.clear()
            val journal = journal()
            upstream.script(
                ANY_WRITE,
                times = Int.MAX_VALUE,
                behavior =
                    UpstreamBehavior {
                        journalled += BrowserAcceptRecovery(journal).pending(RUNNER).singleOrNull()?.restoring == true
                        proceed()
                    },
            )
            block()
        }

    private companion object {
        val WRITE_WAIT = 30.seconds
    }
}

/**
 * [assertNoUnsafeResend]'s rule, with one exception for the Accept's restore: a later PUT to the workout's path is not a
 * resend when a successful GET of its collection showed the earlier one applied, every field as it sent them, its body
 * is the workout's text before the edit, and [journalled] (each write in turn, as [AcceptScenarios]'s spy saw it) shows
 * the restore was recorded before it was sent.
 */
internal fun assertNoUnsafeAcceptResend(
    exchanges: List<UpstreamExchange>,
    journalled: List<Boolean>,
    confirmedAt: Set<Int> = emptySet(),
) {
    val original = SyntheticIntervals.state().workoutsOf(COACH, PLAN_FOLDER).single { it.id == EDITED_WORKOUT }
    val restoreBody =
        IntervalsJson.parseToJsonElement(
            IntervalsJson.encodeToString(
                WorkoutUpdateDto.serializer(),
                WorkoutUpdateDto(checkNotNull(original.name), original.description),
            ),
        )
    val last = mutableMapOf<String, UpstreamExchange>()
    exchanges.filter { it.request.isWrite }.forEachIndexed { ordinal, exchange ->
        val request = exchange.request
        val key = "${request.method} ${request.path}"
        last[key]?.let { first ->
            val between = exchanges.filter { it.sequence in first.sequence + 1 until exchange.sequence }
            val confirmed = confirmedAt.any { it in first.sequence + 1..exchange.sequence }
            val checked = !first.landed && between.any { it.showsNotApplied(first.request) }
            val restore =
                request.route == WORKOUT_ROUTE &&
                    between.any { it.showsApplied(first.request) } &&
                    IntervalsJson.parseToJsonElement(request.body) == restoreBody &&
                    journalled.getOrNull(ordinal) == true
            if (!confirmed && !checked && !restore) {
                fail("$key was sent again after exchange ${first.sequence} without the user or a read showing whether it had landed")
            }
        }
        last[key] = exchange
    }
}

/** The plan record's deviations as stored, read past the Accept's own reservation. */
private suspend fun storedDeviations(harness: WriteHarness): List<AcceptedDeviationRecord> =
    checkNotNull(BrowserPreferencesStore(harness.databaseName).load(COACH, setOf(PreferenceResources.DISPLAY)))
        .preferences.plans
        .getValue("$PLAN_FOLDER")
        .acceptedDeviations

private const val WORKOUT_ROUTE = "/athlete/$COACH/workouts/$EDITED_WORKOUT"

/** Whether this exchange is a successful GET of [write]'s collection whose body shows every field [write] sent. */
private fun UpstreamExchange.showsApplied(write: UpstreamRequest): Boolean {
    if (write.method != "PUT" || request.method != "GET" || request.path != write.path.substringBeforeLast('/')) return false
    if (status !in 200..299 || failure != null) return false
    val listed =
        try {
            IntervalsJson.parseToJsonElement(responseBody.orEmpty()) as? JsonArray
        } catch (e: IllegalArgumentException) {
            null
        } ?: return false
    val id = write.path.substringAfterLast('/')
    val found = listed.firstOrNull { (it as? JsonObject)?.get("id")?.jsonPrimitive?.content == id } as? JsonObject ?: return false
    val sent = IntervalsJson.parseToJsonElement(write.body).jsonObject
    return sent.all { (field, value) -> (found[field] ?: JsonNull) == value }
}

private fun <T> listed(edits: PendingEdits<T>): List<T> =
    when (edits) {
        is PendingEdits.Listed -> edits.pending
        is PendingEdits.Failure -> fail("Pending browser Accepts could not be read: ${edits.message}")
    }

/** An Accept recovery that keeps everything in the tab's memory. */
private class InMemoryAccepts : AcceptRecovery {
    override suspend fun pending(athleteId: String?) = emptyList<PendingAccept>()

    override suspend fun begin(
        athleteId: String,
        ownerId: String,
        folderId: Long,
        workoutId: Long,
        analysedToday: LocalDate?,
    ) = PendingAccept("in-memory", athleteId, ownerId, folderId, workoutId, analysedToday)

    override suspend fun expand(
        pending: PendingAccept,
        next: PendingAccept,
    ) = next

    override suspend fun finish(pending: PendingAccept) = true

    override suspend fun <T> withPending(
        pending: PendingAccept,
        block: suspend () -> T,
    ) = block()
}
