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
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsJson
import com.runningcoach.data.PaceTargetDto
import com.runningcoach.data.StepDto
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.UpstreamExchange
import com.runningcoach.testing.upstream.UpstreamOptions
import com.runningcoach.testing.upstream.UpstreamRequest
import com.runningcoach.testing.upstream.UpstreamState
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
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
        val accepting = acceptSession(session)
        val service = AcceptService(accepting, VerificationRunner(accepting), recovery(tab.harness))
        return when (reviewed) {
            is CalendarEditReview.Checked -> outcome(service.accept(reviewed.preview.suggestion, reviewed.preview.ctx, RUNNER))
            CalendarEditReview.Pending -> {
                val results =
                    if (accept == AcceptMutant.AUTO_CONFIRMS_UNRESOLVED) {
                        listed(service.pendingAccepts()).map { service.confirmCheckedAccept(it.id) }
                    } else {
                        service.reconcile()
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

    private fun recovery(harness: WriteHarness): AcceptRecovery? {
        val browser = BrowserAcceptRecovery(journal(harness))
        return when (accept) {
            AcceptMutant.DESKTOP_SEMANTICS -> null
            AcceptMutant.IN_MEMORY_ONLY -> InMemoryAccepts()
            AcceptMutant.EXPAND_AFTER_FIRST_PUT ->
                object : AcceptRecovery by browser {
                    private var deferred: Pair<PendingAccept, PendingAccept>? = null

                    override suspend fun expand(
                        pending: PendingAccept,
                        next: PendingAccept,
                    ): PendingAccept {
                        if (pending.sending) return checkNotNull(browser.expand(pending, next))
                        return next.also { deferred = pending to next }
                    }

                    override suspend fun <T> withPending(
                        pending: PendingAccept,
                        block: suspend () -> T,
                    ): T {
                        val (before, after) = deferred?.takeIf { it.second == pending } ?: return browser.withPending(pending, block)
                        deferred = null
                        return deferredUntilFirstWrite(harness, { browser.expand(before, after) }) { browser.withPending(pending, block) }
                    }
                }
            AcceptMutant.RESTORE_WITHOUT_JOURNAL ->
                object : AcceptRecovery by browser {
                    override suspend fun expand(
                        pending: PendingAccept,
                        next: PendingAccept,
                    ): PendingAccept? = if (next.restoring && !pending.restoring) next else browser.expand(pending, next)

                    override suspend fun finish(pending: PendingAccept): Boolean =
                        browser.finish(pending) || (pending.restoring && browser.finish(pending.copy(restoring = false)))
                }
            AcceptMutant.WRONG_EVENT ->
                object : AcceptRecovery by browser {
                    override suspend fun expand(
                        pending: PendingAccept,
                        next: PendingAccept,
                    ): PendingAccept? {
                        val wrong = next.event?.takeIf { pending.event == null }?.copy(eventId = SWAPPED_EVENT)
                        return browser.expand(pending, if (wrong == null) next else next.copy(event = wrong))
                    }
                }
            else -> browser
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
        assertNoUnsafeAcceptResend(harness.upstream.exchanges)
    }

    override suspend fun verifyUncertainRecorded(
        harness: WriteHarness,
        reviewed: CalendarEditReview<AcceptReview>,
    ) {
        val pending = BrowserAcceptRecovery(journal(harness)).pending(RUNNER)
        assertEquals(1, pending.size, "The Accept is not recorded as pending")
        val accept = pending.single()
        val workoutPath = "/athlete/$COACH/workouts/$EDITED_WORKOUT"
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
                sent.all { it == workoutPath || accept.event?.eventId == it.substringAfterLast('/').toLong() },
                "The Accept does not record the requests it sent",
            )
            if (sent.count { it == workoutPath } > 1) assertTrue(accept.restoring, "The Accept does not record its restore")
        }
        assertNoUnsafeAcceptResend(harness.upstream.exchanges)
    }
}

/**
 * Accept scenarios the shared matrix does not hold: the event changing in intervals.icu between the two PUTs, which puts
 * the workout back, and a crash while that restore is in flight.
 */
internal class AcceptScenarios(
    private val path: AcceptWritePath,
) {
    suspend fun runAll() {
        anEventChangedMidwayPutsTheWorkoutBack()
        aCrashWhileRestoringIsRecordedAndSettles()
    }

    /** The event is edited elsewhere just after the workout PUT lands: the workout is put back and nothing stays pending. */
    suspend fun anEventChangedMidwayPutsTheWorkoutBack() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            upstream.script(ANY_WRITE, behavior = Faults.externalEditAfter(::editEventElsewhere))
            assertEquals(WriteOutcome.FAILED, path.write(tab, reviewed), "A restored Accept was not reported as failed")
            assertRestored()
        }

    /** The tab crashes while the restore is in flight: it is recorded, stays held until it lands, then settles. */
    suspend fun aCrashWhileRestoringIsRecordedAndSettles() =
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
                    entered.await()
                    // A real crash runs no cleanup code, so the restore must be recorded before it is answered.
                    path.verifyUncertainRecorded(this@scenario, reviewed)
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
                // Settled with no write; accepting again is then refused, as the event no longer matches the workout.
                assertEquals(WriteOutcome.BLOCKED, retryWhileBusy { path.write(second, path.review(second)) })
                assertEquals(writes, upstream.writes().size, "Settling the restore sent a write")
                assertRestored()
            } finally {
                release.complete(Unit)
            }
        }

    private fun editEventElsewhere(state: UpstreamState): UpstreamState =
        state.editEvent(RUNNER, EDITED_EVENT) { it.copy(name = "Changed elsewhere") }

    private suspend fun WriteHarness.assertRestored() {
        val original = SyntheticIntervals.state().workoutsOf(COACH, PLAN_FOLDER).single { it.id == EDITED_WORKOUT }
        val workout = upstream.state.workoutsOf(COACH, PLAN_FOLDER).single { it.id == EDITED_WORKOUT }
        assertEquals(original.name to original.description, workout.name to workout.description, "The workout was not put back")
        assertEquals("Changed elsewhere", upstream.state.event(RUNNER, EDITED_EVENT).name, "The changed event was overwritten")
        assertTrue(upstream.writes().none { "/events/" in it.path }, "The changed event was written")
        val journal = BrowserWriteJournal(databaseName, COACH)
        assertTrue(BrowserAcceptRecovery(journal).pending(RUNNER).isEmpty(), "The restored Accept stays pending")
        assertNoUnsafeAcceptResend(upstream.exchanges)
    }

    private suspend fun scenario(block: suspend WriteHarness.() -> Unit) =
        withWriteHarness(path.upstream()) {
            path.seed(this)
            block()
        }
}

/**
 * [assertNoUnsafeResend], except that a later write to the same path is not a resend once a successful GET of its
 * collection showed the earlier one applied, every field as it sent them: the earlier request had then finished, as an
 * Accept requires before it puts its workout back.
 */
internal fun assertNoUnsafeAcceptResend(exchanges: List<UpstreamExchange>) {
    val last = mutableMapOf<String, UpstreamExchange>()
    exchanges.forEach { exchange ->
        val request = exchange.request
        if (!request.isWrite) return@forEach
        val key = "${request.method} ${request.path}"
        last[key]?.let { first ->
            val between = exchanges.filter { it.sequence in first.sequence + 1 until exchange.sequence }
            val checked = !first.landed && between.any { it.showsNotApplied(first.request) }
            val finished = between.any { it.showsApplied(first.request) }
            if (!checked && !finished) {
                fail("$key was sent again after exchange ${first.sequence} without the user or a read showing whether it had landed")
            }
        }
        last[key] = exchange
    }
}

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
