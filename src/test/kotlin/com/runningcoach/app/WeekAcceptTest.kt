package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.InjuryReportRecord
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.WeekLevelsRecord
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.WeekEdit
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.LooseCalendar
import com.runningcoach.testing.LooseCalendar.Put
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.testClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.plus
import kotlinx.datetime.toJavaLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Rule 1's week card's one Accept (DOMAIN "§6 rule 1"): every workout it changes written in date order, checked first and
 * read back, and on any failure, lost answer, read-back mismatch or cancellation the ones already written restored, the
 * last first, each only while it still holds its edit. On calendar workouts and on the applied plan. Synthetic athletes.
 */
class WeekAcceptTest {
    @TempDir
    lateinit var dir: Path

    private var server = FakeIntervalsServer()
    private val today = PlanFixtures.TODAY
    private val clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
    private val store by lazy { PreferencesStore(dir.resolve("preferences.json")) }
    private val nextMonday = mondayOnOrBefore(today).plusWeeks(1)
    private lateinit var calendar: LooseCalendar
    private lateinit var session: AthleteSession

    /**
     * A calendar of five loose easy runs next week, Monday to Thursday and Saturday, of [runs]' distances, by default 13 km
     * each, 65 km against the athlete's recent 40 km, at their own easy band, or, with [plan], that plan and no loose run.
     */
    private fun fresh(
        plan: LooseCalendar.Plan? = null,
        runs: List<String> = List(5) { "13km" },
    ): LooseCalendar {
        server = FakeIntervalsServer()
        val cal = LooseCalendar(server, OWNER, today, plan = plan)
        cal.events.removeIf { it.id == LooseCalendar.EVENT_ID }
        if (plan == null) {
            listOf(0, 1, 2, 3, 5).zip(runs).forEachIndexed { i, (day, run) ->
                cal.events +=
                    LooseCalendar.Event(LOOSE_BASE + i, nextMonday.plusDays(day.toLong()), "Easy Run", "- Easy $run ${cal.easyBand} Pace")
            }
        }
        return cal
    }

    private suspend fun TestScope.analyse(
        cal: LooseCalendar = fresh(),
        units: String = "KILOMETRES",
        plans: Map<String, PlanRecord> = emptyMap(),
        folderId: Long? = null,
    ): AnalysisContext {
        calendar = cal
        store.update { it.copy(ownerAthleteId = OWNER, athletes = mapOf(OWNER to cal.settings), plans = plans) }
        val services = AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))
        val shown = if (units == "KILOMETRES") DistanceUnit.KM else DistanceUnit.MI
        session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services, displayUnit = shown)
        return AnalysisService(session).analyse(folderId, null)
    }

    /**
     * [PLAN_WEEK] from next Monday, applied unless [applied] is false, its [stepsOnly] workouts served with steps alone,
     * analysed with [record] stored.
     */
    private suspend fun TestScope.analysePlan(
        applied: Boolean = true,
        stepsOnly: Set<Int> = emptySet(),
        record: PlanRecord = record(),
    ): AnalysisContext {
        val plan = LooseCalendar.Plan(PLAN_ID, nextMonday, PLAN_WEEK, applied = applied, stepsOnly = stepsOnly)
        return analyse(fresh(plan), plans = mapOf("$PLAN_ID" to record), folderId = PLAN_ID)
    }

    /** The accepted deviations [PLAN_ID]'s stored record holds now. */
    private fun storedDeviations(): List<AcceptedDeviationRecord> =
        store
            .load()
            .plans
            .getValue("$PLAN_ID")
            .acceptedDeviations

    /**
     * Fails the read-back GET of the second slot's event: after the check before writing, the first slot's event read and
     * read-back, and the second's event read.
     */
    private fun failSecondSlotReadBack() {
        repeat(4) { calendar.gets += { true } }
        calendar.gets += { false }
    }

    private fun planCard(context: AnalysisContext): Suggestion =
        context.suggestions.single { !it.calendarWorkout && it.action == SuggestionAction.TrimWeek }

    private suspend fun acceptPlan(context: AnalysisContext): AcceptResult =
        accept().accept(planCard(context), checkNotNull(context.accept), OWNER)

    /** The applied plan's calendar event of workout [workoutId]. */
    private fun eventOf(workoutId: Long): Long = calendar.events.single { it.planWorkoutId == workoutId }.id

    private fun workoutPut(workoutId: Long) = "PUT /athlete/$OWNER/workouts/$workoutId"

    private fun eventPut(eventId: Long) = "PUT /athlete/$OWNER/events/$eventId"

    private fun workoutObject(workoutId: Long) = WrittenObject(WrittenObject.WORKOUT, "$workoutId")

    private fun eventObject(eventId: Long) = WrittenObject(WrittenObject.EVENT, "$eventId")

    /** Whether workout [edit]'s workout and its calendar event both hold its text before the edit. */
    private fun assertBefore(edit: WeekEdit) {
        assertEquals(edit.before.text, calendar.workoutText(edit.workoutId), "workout ${edit.workoutId}")
        assertEquals(edit.before.text, event(eventOf(edit.workoutId)).description, "event of ${edit.workoutId}")
    }

    private fun accept() = AcceptService(session, VerificationRunner(session))

    private fun weekCard(context: AnalysisContext): Suggestion =
        context.suggestions.single { it.ruleId == RuleIds.rule(1) && it.action == SuggestionAction.TrimWeek }

    private suspend fun acceptWeek(context: AnalysisContext): AcceptResult =
        accept().acceptCalendar(weekCard(context), checkNotNull(context.calendar))

    private fun writes() = server.writes().map { "${it.method} ${it.path}" }

    private fun event(id: Long) = calendar.events.single { it.id == id }

    @Test
    fun `a calendar week card writes every event it changes in date order, reads them back, and touches no other`() =
        runTest {
            val context = analyse()
            val card = weekCard(context)
            val edits = card.weekEdits.sortedBy { it.date }
            assertTrue(edits.size >= 2 && edits.all { it.writable }, "${card.weekEdits}")

            val result = assertIs<AcceptResult.Success>(acceptWeek(context))

            assertEquals(edits.map { WrittenObject(WrittenObject.EVENT, "${it.workoutId}") }, result.written)
            assertEquals(edits.map { "PUT /athlete/$OWNER/events/${it.workoutId}" }, writes())
            edits.forEach { assertEquals(it.after.text, event(it.workoutId).description) }
        }

    @Test
    fun `a calendar week card with any event changed since the analysis is stale and writes none`() =
        runTest {
            val context = analyse()
            val last = weekCard(context).weekEdits.maxBy { it.date }
            event(last.workoutId).description = "Changed by the athlete"

            assertEquals(AcceptResult.Stale, acceptWeek(context))
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `a PUT refused partway restores the events written before it, the last first, and lists them as restored`() =
        runTest {
            val context = analyse()
            val (first, second, third) = weekCard(context).weekEdits.sortedBy { it.date }
            calendar.puts += listOf(Put.OK, Put.OK, Put.REJECT)

            val result = assertIs<AcceptResult.Failure>(acceptWeek(context))

            assertEquals(
                listOf(first.workoutId, second.workoutId, third.workoutId, second.workoutId, first.workoutId),
                calendar.sent.map { it.first },
            )
            assertEquals(listOf(second, first).map { WrittenObject(WrittenObject.EVENT, "${it.workoutId}") }, result.restored)
            assertEquals(emptyList(), result.written)
            assertEquals(emptyList(), result.uncertain)
            listOf(first, second, third).forEach { assertEquals(it.before.text, event(it.workoutId).description) }
        }

    @Test
    fun `an event changed in intervals icu before its restore is left as it is and listed as written`() =
        runTest {
            val context = analyse()
            val (first, second) = weekCard(context).weekEdits.sortedBy { it.date }
            calendar.puts += listOf(Put.OK, Put.OK, Put.REJECT)
            // The check before writing, the second event's restore read, then the first's, which finds it changed.
            calendar.gets += { true }
            calendar.gets += { true }
            calendar.gets += {
                it.events.single { e -> e.id == first.workoutId }.description = "Changed by the athlete"
                true
            }

            val result = assertIs<AcceptResult.Failure>(acceptWeek(context))

            assertTrue("was changed in intervals.icu since this Accept wrote it" in result.message, result.message)
            assertEquals(listOf(WrittenObject(WrittenObject.EVENT, "${first.workoutId}")), result.written)
            assertEquals(listOf(WrittenObject(WrittenObject.EVENT, "${second.workoutId}")), result.restored)
            assertEquals("Changed by the athlete", event(first.workoutId).description)
        }

    @Test
    fun `a PUT whose answer was lost after it landed is restored with those before it`() =
        runTest {
            val context = analyse()
            val (first, second) = weekCard(context).weekEdits.sortedBy { it.date }
            calendar.puts += Put.OK
            calendar.failEveryAttempt(Put.LOST_APPLIED)

            val result = assertIs<AcceptResult.Failure>(acceptWeek(context))

            assertEquals(listOf(second, first).map { WrittenObject(WrittenObject.EVENT, "${it.workoutId}") }, result.restored)
            listOf(first, second).forEach { assertEquals(it.before.text, event(it.workoutId).description) }
        }

    @Test
    fun `a read-back that differs restores every event written, the last first`() =
        runTest {
            val context = analyse()
            val edits = weekCard(context).weekEdits.sortedBy { it.date }
            calendar.puts += Put.OK
            calendar.puts += Put.IGNORED

            val result = assertIs<AcceptResult.Failure>(acceptWeek(context))

            assertTrue("did not read back as written" in result.message, result.message)
            edits.forEach { assertEquals(it.before.text, event(it.workoutId).description) }
            // The second, which never took the edit, still holds its text and gets no restore PUT.
            assertEquals(
                edits.reversed().map { it.workoutId }.filterNot { it == edits[1].workoutId },
                calendar.sent.drop(edits.size).map { it.first },
            )
        }

    @Test
    fun `an Accept cancelled during a later PUT restores that event and those before it before it ends`() =
        runTest {
            val context = analyse()
            val (first, second) = weekCard(context).weekEdits.sortedBy { it.date }
            calendar.holdPutNumber = 2
            calendar.releasePut = CompletableDeferred()

            val pending = async { acceptWeek(context) }
            calendar.putStarted.await()
            pending.cancel()
            pending.join()

            assertEquals(listOf(first.workoutId, second.workoutId, second.workoutId, first.workoutId), calendar.sent.map { it.first })
            listOf(first, second).forEach { assertEquals(it.before.text, event(it.workoutId).description) }
            assertTrue(OWNER !in session.writes.inFlight.value)
        }

    @Test
    fun `an easy run the excess would cut below the floor stops on it, 2 mi in miles and 3 km in kilometres`() =
        runTest {
            // Four long easy runs and a short one: cut in proportion, the short one would go under the floor.
            val cases =
                listOf(
                    Triple("MILES", listOf("10mi", "10mi", "2.5mi", "10mi", "10mi"), 2 * 1609.344),
                    Triple("KILOMETRES", listOf("16km", "16km", "4km", "16km", "16km"), 3000.0),
                )
            for ((units, runs, floor) in cases) {
                val card = weekCard(analyse(fresh(runs = runs), units = units))
                val small = card.weekEdits.single { it.workoutId == LOOSE_BASE + 2 }

                assertEquals(floor, small.volumeAfter, 1e-9, "$units $small")
                card.weekEdits.forEach { assertTrue(it.volumeAfter >= floor - 1e-6, "$units $it") }
                val shown = if (units == "MILES") "none below 2.0 mi" else "none below 3.0 km"
                assertTrue(shown in card.reason, "$units ${card.reason}")
                assertTrue(card.title!!.endsWith(if (units == "MILES") "mi allowed" else "km allowed"), "${card.title}")
            }
        }

    @Test
    fun `a restore PUT that fails leaves that event listed as written, and the events restored before it as restored`() =
        runTest {
            val context = analyse()
            val (first, second, third) = weekCard(context).weekEdits.sortedBy { it.date }
            // The third PUT is refused, then the second's restore too; the first's restore goes through.
            calendar.puts += listOf(Put.OK, Put.OK, Put.REJECT, Put.REJECT)

            val result = assertIs<AcceptResult.Failure>(acceptWeek(context))

            assertEquals(listOf(eventObject(second.workoutId)), result.written)
            assertEquals(listOf(eventObject(first.workoutId)), result.restored)
            assertEquals(emptyList(), result.uncertain)
            assertTrue("Restoring calendar event ${second.workoutId} failed." in result.message, result.message)
            assertEquals(second.after.text, event(second.workoutId).description)
            assertEquals(first.before.text, event(first.workoutId).description)
            assertEquals(third.before.text, event(third.workoutId).description)
        }

    @Test
    fun `a read-back GET that fails names it and lists every event written, restoring none`() =
        runTest {
            val context = analyse()
            val edits = weekCard(context).weekEdits.sortedBy { it.date }
            // The check before writing reads the calendar; the read-back after the PUTs fails.
            calendar.gets += { true }
            calendar.gets += { false }

            val result = assertIs<AcceptResult.Failure>(acceptWeek(context))

            assertEquals("GET /athlete/$OWNER/events", result.failedCall)
            assertEquals(edits.map { eventObject(it.workoutId) }, result.written)
            assertEquals(emptyList(), result.restored)
            assertEquals(edits.size, calendar.sent.size)
            edits.forEach { assertEquals(it.after.text, event(it.workoutId).description) }
        }

    @Test
    fun `a calendar that can't be read before writing is not writable and sends nothing`() =
        runTest {
            val context = analyse()
            calendar.gets += { false }

            assertEquals(AcceptResult.NotWritable(AcceptService.CALENDAR_UNREAD_REASON), acceptWeek(context))
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `a calendar week card is stale once the athlete's settings changed since the analysis, and sends nothing`() =
        runTest {
            val context = analyse()
            store.update {
                it.copy(
                    athletes = mapOf(OWNER to calendar.settings.copy(injuryReports = listOf(InjuryReportRecord("$today", "sore calf")))),
                )
            }

            assertEquals(AcceptResult.Stale, acceptWeek(context))
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `a calendar week card is stale once one of its events moved to another day of the week, and sends nothing`() =
        runTest {
            val context = analyse()
            val edits = weekCard(context).weekEdits.sortedBy { it.date }
            val free =
                generateSequence(edits.first().date) { it.plus(1, kotlinx.datetime.DateTimeUnit.DAY) }.first { day ->
                    edits.none {
                        it.date ==
                            day
                    }
                }
            assertTrue(free < edits.last().date, "$free")
            // Moved within the dates the check reads, holding the same name and text.
            event(edits[1].workoutId).date = free.toJavaLocalDate()

            assertEquals(AcceptResult.Stale, acceptWeek(context))
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `a calendar event read back on another day than its own is a mismatch, and the events still on theirs are restored`() =
        runTest {
            val context = analyse()
            val edits = weekCard(context).weekEdits.sortedBy { it.date }
            val moved = edits[1]
            val free =
                generateSequence(edits.first().date) { it.plus(1, kotlinx.datetime.DateTimeUnit.DAY) }.first { day ->
                    edits.none {
                        it.date ==
                            day
                    }
                }
            // The check before writing is answered as it is; the read-back after the PUTs finds the second event, holding
            // its edit, moved to a free day the read covers.
            calendar.gets += { true }
            calendar.gets += {
                it.events.single { e -> e.id == moved.workoutId }.date = free.toJavaLocalDate()
                true
            }

            val result = assertIs<AcceptResult.Failure>(acceptWeek(context))

            assertEquals("GET /athlete/$OWNER/events", result.failedCall)
            assertTrue("Calendar event ${moved.workoutId} did not read back as written." in result.message, result.message)
            // Off its day it is not the event the card wrote, so it is left; every other one is restored, the last first.
            assertEquals(listOf(eventObject(moved.workoutId)), result.written)
            assertEquals(edits.reversed().filterNot { it == moved }.map { eventObject(it.workoutId) }, result.restored)
            assertEquals(
                edits.map { it.workoutId } + edits.reversed().filterNot { it == moved }.map { it.workoutId },
                calendar.sent.map { it.first },
            )
            edits.filterNot { it == moved }.forEach { assertEquals(it.before.text, event(it.workoutId).description) }
        }

    @Test
    fun `a plan week card edits each workout in place with its event, in date order, and restores them the last first`() =
        runTest {
            val plan = LooseCalendar.Plan(PLAN_ID, nextMonday, PLAN_WEEK)
            val context = analyse(fresh(plan), plans = mapOf("$PLAN_ID" to record()))
            val card = context.suggestions.single { !it.calendarWorkout && it.action == SuggestionAction.TrimWeek }
            val edits = card.weekEdits.sortedBy { it.date }
            assertTrue(edits.size >= 2 && edits.all { it.writable }, "$card")
            val eventOf = { workoutId: Long -> calendar.events.single { it.planWorkoutId == workoutId }.id }

            val written = assertIs<AcceptResult.Success>(accept().accept(card, checkNotNull(context.accept), OWNER))

            assertEquals(edits.flatMap { listOf(workoutObject(it.workoutId), eventObject(eventOf(it.workoutId))) }, written.written)
            assertEquals(
                edits.flatMap {
                    listOf(
                        "PUT /athlete/$OWNER/workouts/${it.workoutId}",
                        "PUT /athlete/$OWNER/events/${eventOf(it.workoutId)}",
                    )
                },
                writes(),
            )
            edits.forEach { assertEquals(it.after.text, calendar.workoutText(it.workoutId)) }

            // Analysed again from the plan as written before, the second event PUT is refused: the second workout, then
            // the first event and workout, are restored.
            val again = analyse(fresh(plan), plans = mapOf("$PLAN_ID" to record()))
            val retry = again.suggestions.single { !it.calendarWorkout && it.action == SuggestionAction.TrimWeek }
            val (one, two) = retry.weekEdits.sortedBy { it.date }
            calendar.puts += listOf(Put.OK, Put.REJECT)

            val failed = assertIs<AcceptResult.Failure>(accept().accept(retry, checkNotNull(again.accept), OWNER))

            assertEquals(
                listOf(
                    "PUT /athlete/$OWNER/workouts/${one.workoutId}",
                    "PUT /athlete/$OWNER/events/${eventOf(one.workoutId)}",
                    "PUT /athlete/$OWNER/workouts/${two.workoutId}",
                    "PUT /athlete/$OWNER/events/${eventOf(two.workoutId)}",
                    "PUT /athlete/$OWNER/workouts/${two.workoutId}",
                    "PUT /athlete/$OWNER/events/${eventOf(one.workoutId)}",
                    "PUT /athlete/$OWNER/workouts/${one.workoutId}",
                ),
                writes(),
            )
            listOf(one, two).forEach { assertEquals(it.before.text, calendar.workoutText(it.workoutId)) }
            assertTrue(WrittenObject(WrittenObject.WORKOUT, "${one.workoutId}") in failed.restored, "$failed")
        }

    @Test
    fun `a plan week card is stale once any of its workouts changed since the analysis, and sends nothing`() =
        runTest {
            val context = analysePlan()
            val last = planCard(context).weekEdits.maxBy { it.date }
            calendar.editWorkout(last.workoutId, "- easy 9km 5:44/km-6:22/km Pace")

            assertEquals(AcceptResult.Stale, acceptPlan(context))
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `a plan week card with a workout on two calendar events is not writable and sends nothing`() =
        runTest {
            val context = analysePlan()
            val second = planCard(context).weekEdits.sortedBy { it.date }[1]
            val own = event(eventOf(second.workoutId))
            calendar.events +=
                LooseCalendar.Event(
                    DUPLICATE_EVENT,
                    own.date,
                    own.name,
                    own.description,
                    planFolderId = PLAN_ID,
                    planWorkoutId = second.workoutId,
                )

            assertEquals(AcceptResult.NotWritable(AcceptService.eventCountReason(2)), acceptPlan(context))
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `a plan week card cancelled during the second event PUT restores that slot, then the first, event before workout`() =
        runTest {
            val context = analysePlan()
            val (one, two) = planCard(context).weekEdits.sortedBy { it.date }
            calendar.holdPutNumber = 2
            calendar.releasePut = CompletableDeferred()

            val pending = async { acceptPlan(context) }
            calendar.putStarted.await()
            pending.cancel()
            pending.join()

            assertEquals(
                listOf(
                    workoutPut(one.workoutId),
                    eventPut(eventOf(one.workoutId)),
                    workoutPut(two.workoutId),
                    eventPut(eventOf(two.workoutId)),
                    eventPut(eventOf(two.workoutId)),
                    workoutPut(two.workoutId),
                    eventPut(eventOf(one.workoutId)),
                    workoutPut(one.workoutId),
                ),
                writes(),
            )
            listOf(one, two).forEach(::assertBefore)
            assertTrue(OWNER !in session.writes.inFlight.value)
        }

    @Test
    fun `a plan workout PUT whose answer was lost after it landed is restored, then the slots before it`() =
        runTest {
            val context = analysePlan()
            val (one, two, three) = planCard(context).weekEdits.sortedBy { it.date }
            calendar.workoutPuts += Put.OK
            calendar.failEveryWorkoutAttempt(Put.LOST_APPLIED)

            val result = assertIs<AcceptResult.Failure>(acceptPlan(context))

            assertEquals(
                listOf(workoutObject(two.workoutId), eventObject(eventOf(one.workoutId)), workoutObject(one.workoutId)),
                result.restored,
            )
            assertEquals(emptyList(), result.written)
            assertEquals(
                listOf(workoutPut(two.workoutId), eventPut(eventOf(one.workoutId)), workoutPut(one.workoutId)),
                writes().takeLast(3),
            )
            assertTrue(writes().none { it == workoutPut(three.workoutId) || it == eventPut(eventOf(two.workoutId)) }, "${writes()}")
            listOf(one, two, three).forEach(::assertBefore)
        }

    @Test
    fun `an earlier slot's event changed in intervals icu before its restore is listed as written and left as it is`() =
        runTest {
            val context = analysePlan()
            val (one, two) = planCard(context).weekEdits.sortedBy { it.date }
            calendar.puts += listOf(Put.OK, Put.REJECT)
            // The check before writing, the first slot's event read and read-back, the second's event read, then the first
            // event's restore read, which finds it changed.
            repeat(4) { calendar.gets += { true } }
            calendar.gets += {
                it.events.single { e -> e.planWorkoutId == one.workoutId }.description = "Changed by the athlete"
                true
            }

            val result = assertIs<AcceptResult.Failure>(acceptPlan(context))

            assertEquals(listOf(eventObject(eventOf(one.workoutId))), result.written)
            assertEquals(listOf(workoutObject(two.workoutId), workoutObject(one.workoutId)), result.restored)
            assertTrue("was changed in intervals.icu since this Accept wrote it" in result.message, result.message)
            assertEquals("Changed by the athlete", event(eventOf(one.workoutId)).description)
            listOf(one, two).forEach { assertEquals(it.before.text, calendar.workoutText(it.workoutId)) }
        }

    @Test
    fun `a slot's read-back GET that fails restores nothing, lists it and the slots before it as written, and sends no later one`() =
        runTest {
            val context = analysePlan()
            val edits = planCard(context).weekEdits.sortedBy { it.date }
            assertEquals(4, edits.size, "$edits")
            val (one, two) = edits
            // The check before writing, the first slot's event read and read-back, the second's event read; then the
            // second's read-back of its event fails.
            repeat(4) { calendar.gets += { true } }
            calendar.gets += { false }

            val result = assertIs<AcceptResult.Failure>(acceptPlan(context))

            assertEquals("GET /athlete/$OWNER/events", result.failedCall)
            assertEquals(
                listOf(one, two).flatMap { listOf(workoutObject(it.workoutId), eventObject(eventOf(it.workoutId))) },
                result.written,
            )
            assertEquals(emptyList(), result.restored)
            assertEquals(emptyList(), result.uncertain)
            assertTrue(
                result.message.endsWith("The workout before it was written and read back. The 2 workouts after it weren't sent."),
                result.message,
            )
            assertEquals(
                listOf(one, two).flatMap { listOf(workoutPut(it.workoutId), eventPut(eventOf(it.workoutId))) },
                writes(),
            )
            listOf(one, two).forEach { assertEquals(it.after.text, calendar.workoutText(it.workoutId)) }
        }

    @Test
    fun `a plan week card with a steps-only workout its text would not restore exactly is not writable and sends nothing`() =
        runTest {
            // The first 8 km easy run, served with its steps alone, each with both a distance and a time, as intervals.icu
            // reads them back: the text it would be restored from writes only one.
            val context = analysePlan(stepsOnly = setOf(2))
            val card = planCard(context)
            val stepsOnly = LooseCalendar.Plan(PLAN_ID, nextMonday, PLAN_WEEK).workoutId(2)
            // The analysis already lists its edit as not writable; the Accept refuses it under the lock all the same.
            assertEquals(listOf(false), card.weekEdits.filter { it.workoutId == stepsOnly }.map { it.writable }, "${card.weekEdits}")
            val forced = card.copy(weekEdits = card.weekEdits.map { if (it.workoutId == stepsOnly) it.copy(writable = true) else it })

            assertEquals(
                AcceptResult.NotWritable(AcceptService.UNRESTORABLE_REASON),
                accept().accept(forced, checkNotNull(context.accept), OWNER),
            )
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `a plan week card whose calendar can't be read before writing is not writable and sends nothing`() =
        runTest {
            val context = analysePlan()
            calendar.gets += { false }

            assertEquals(AcceptResult.NotWritable(AcceptService.EVENTS_UNREAD_REASON), acceptPlan(context))
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `a plan week card with one workout's calendar event edited in intervals icu is not writable and sends nothing`() =
        runTest {
            val context = analysePlan()
            val last = planCard(context).weekEdits.maxBy { it.date }
            event(eventOf(last.workoutId)).description = "- easy 9km 5:44/km-6:22/km Pace"

            assertEquals(AcceptResult.NotWritable(AcceptService.EVENT_CHANGED_REASON), acceptPlan(context))
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `a plan slot that does not read back as written is restored, then the slots before it, event before workout`() =
        runTest {
            val context = analysePlan()
            val (one, two, three) = planCard(context).weekEdits.sortedBy { it.date }
            // The second workout PUT is answered but not applied; its event takes the edit.
            calendar.workoutPuts += listOf(Put.OK, Put.IGNORED)

            val result = assertIs<AcceptResult.Failure>(acceptPlan(context))

            assertEquals("GET /athlete/$OWNER/workouts", result.failedCall)
            assertTrue(result.message.startsWith("workout ${two.workoutId} did not read back as written."), result.message)
            assertEquals(
                listOf(eventObject(eventOf(two.workoutId)), eventObject(eventOf(one.workoutId)), workoutObject(one.workoutId)),
                result.restored,
            )
            assertEquals(emptyList(), result.written)
            // The second workout, which never took the edit, still holds its text and gets no restore PUT.
            assertEquals(
                listOf(
                    workoutPut(one.workoutId),
                    eventPut(eventOf(one.workoutId)),
                    workoutPut(two.workoutId),
                    eventPut(eventOf(two.workoutId)),
                    eventPut(eventOf(two.workoutId)),
                    eventPut(eventOf(one.workoutId)),
                    workoutPut(one.workoutId),
                ),
                writes(),
            )
            listOf(one, two, three).forEach(::assertBefore)
        }

    @Test
    fun `a slot's read-back GET that fails drops the deviations of every workout written and keeps the others`() =
        runTest {
            val ids = PLAN_WEEK.indices.map { LooseCalendar.Plan(PLAN_ID, nextMonday, PLAN_WEEK).workoutId(it) }
            val deviations = ids.map { AcceptedDeviationRecord(it, "${nextMonday.plusDays(1)}", "Limited day", null, "Short day $it") }
            val context = analysePlan(record = record().copy(acceptedDeviations = deviations))
            val (one, two) = planCard(context).weekEdits.sortedBy { it.date }
            failSecondSlotReadBack()

            val result = assertIs<AcceptResult.Failure>(acceptPlan(context))

            assertEquals("GET /athlete/$OWNER/events", result.failedCall)
            assertEquals(emptyList(), result.restored)
            // The first slot, read back, and the second, written but unverified, end theirs; the rest keep theirs.
            assertEquals(deviations.filterNot { it.workoutId == one.workoutId || it.workoutId == two.workoutId }, storedDeviations())
            assertTrue(!result.message.endsWith(AcceptService.DEVIATIONS_NOT_DROPPED), result.message)
        }

    @Test
    fun `a slot's read-back GET that fails says so when the written workouts' deviations can't be dropped`() =
        runTest {
            // The first two easy runs, the slots written.
            val written = listOf(0, 2).map { LooseCalendar.Plan(PLAN_ID, nextMonday, PLAN_WEEK).workoutId(it) }
            val deviations = written.map { AcceptedDeviationRecord(it, "${nextMonday.plusDays(1)}", "Limited day", null, "Short day") }
            val context = analysePlan(record = record().copy(acceptedDeviations = deviations))
            assertEquals(
                written,
                planCard(context)
                    .weekEdits
                    .sortedBy { it.date }
                    .take(2)
                    .map { it.workoutId },
            )
            failSecondSlotReadBack()
            // The preferences file still reads, but nothing can be written beside it.
            assertTrue(dir.toFile().setWritable(false))
            val result =
                try {
                    acceptPlan(context)
                } finally {
                    dir.toFile().setWritable(true)
                }

            val failure = assertIs<AcceptResult.Failure>(result)
            assertTrue(failure.message.endsWith(" ${AcceptService.DEVIATIONS_NOT_DROPPED}"), failure.message)
            assertEquals(4, failure.written.size, "${failure.written}")
            assertEquals(deviations, storedDeviations())
        }

    @Test
    fun `a week card of a folder that is not the applied plan writes its workouts alone and restores only workouts`() =
        runTest {
            val context = analysePlan(applied = false)
            val edits = planCard(context).weekEdits.sortedBy { it.date }
            assertTrue(edits.size >= 3 && edits.all { it.writable }, "$edits")

            val written = assertIs<AcceptResult.Success>(acceptPlan(context))

            assertEquals(edits.map { workoutObject(it.workoutId) }, written.written)
            assertEquals(edits.map { workoutPut(it.workoutId) }, writes())
            edits.forEach { assertEquals(it.after.text, calendar.workoutText(it.workoutId)) }

            // Analysed again from the plan as written before, the second workout PUT's answer is lost after it landed.
            val again = analysePlan(applied = false)
            val (one, two, three) = planCard(again).weekEdits.sortedBy { it.date }
            calendar.workoutPuts += Put.OK
            calendar.failEveryWorkoutAttempt(Put.LOST_APPLIED)

            val failed = assertIs<AcceptResult.Failure>(acceptPlan(again))

            assertTrue(writes().all { it.startsWith("PUT /athlete/$OWNER/workouts/") }, "${writes()}")
            assertEquals(listOf(workoutObject(two.workoutId), workoutObject(one.workoutId)), failed.restored)
            assertEquals(emptyList(), failed.written)
            assertTrue(writes().none { it == workoutPut(three.workoutId) }, "${writes()}")
            listOf(one, two, three).forEach { assertEquals(it.before.text, calendar.workoutText(it.workoutId)) }
        }

    private fun record() =
        PlanRecord(
            folderId = PLAN_ID,
            ownerId = OWNER,
            athleteId = OWNER,
            method = MethodId.DANIELS.name,
            origin = PlanOrigin.GENERATED,
            planType = PlanType.BASE.name,
            runsPerWeek = 5,
            distanceUnit = "KM",
            walksCounted = false,
            levels = WeekLevelsRecord(LEVEL_M, listOf(LEVEL_M)),
        )

    private companion object {
        const val OWNER = "i700002"
        const val PLAN_ID = 7L
        const val LOOSE_BASE = 9400L
        const val DUPLICATE_EVENT = 9500L
        const val LEVEL_M = 36_000.0

        /** A 46 km plan week, labelled as the app writes plans: 26 km easy, a threshold session and a 14 km long run. */
        val PLAN_WEEK =
            listOf(
                Triple(1, "Easy 10 km", "- easy 10km 5:44/km-6:22/km Pace"),
                Triple(
                    2,
                    "Threshold",
                    "- warm up 2km 5:44/km-6:22/km Pace\n- T 6km 4:40/km-4:48/km Pace\n- cool down 2km 5:44/km-6:22/km Pace",
                ),
                Triple(3, "Easy 8 km", "- easy 8km 5:44/km-6:22/km Pace"),
                Triple(5, "Easy 8 km", "- easy 8km 5:44/km-6:22/km Pace"),
                Triple(6, "Long run", "- long 14km 5:44/km-6:22/km Pace"),
            )
    }
}
