package com.runningcoach.app

import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.DisplayPrefs
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.MovedEventRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.LooseEdits
import com.runningcoach.domain.MoveCheck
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
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Moving and deleting a calendar workout that is not part of a plan (DOMAIN "Moving and deleting calendar workouts"):
 * one PUT of the event's date, or one DELETE of the event, checked again under the write lock, read back, and restored
 * only while the event still holds the move. Nothing else is written. Synthetic athletes only.
 */
class CalendarWorkoutEditServiceTest {
    private suspend fun CalendarWorkoutEditService.preview(
        eventId: Long,
        date: LocalDate,
        destination: LocalDate?,
    ) = preview(eventId, date.toKotlinLocalDate(), destination?.toKotlinLocalDate())

    private suspend fun CalendarWorkoutEditService.entryStatus(
        eventId: Long,
        date: LocalDate,
    ) = entryStatus(eventId, date.toKotlinLocalDate())

    @TempDir
    lateinit var dir: Path

    private var server = FakeIntervalsServer()
    private val today = PlanFixtures.TODAY
    private val clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
    private val store by lazy { PreferencesStore(dir.resolve("preferences.json")) }
    private val tuesday = mondayOnOrBefore(today).plusWeeks(1).with(DayOfWeek.TUESDAY)
    private val wednesday = tuesday.plusDays(1)
    private lateinit var calendar: LooseCalendar
    private lateinit var session: AthleteSession

    private fun TestScope.service(
        cal: LooseCalendar = LooseCalendar(server, OWNER, today),
        away: List<AwayPeriodRecord> = emptyList(),
        plans: Map<String, PlanRecord> = emptyMap(),
        edits: Boolean = true,
        coached: List<String> = emptyList(),
    ): CalendarWorkoutEditService {
        calendar = cal
        store.update {
            it.copy(
                ownerAthleteId = OWNER,
                athletes = mapOf(OWNER to cal.settings.copy(awayPeriods = away)),
                display = DisplayPrefs(units = "KILOMETRES"),
                plans = plans,
            )
        }
        val services =
            AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler), edits)
        session = AthleteSession(testClient(server), OWNER, listOf(OWNER) + coached, services)
        return CalendarWorkoutEditService(session)
    }

    /** A service on the same intervals.icu and preferences as the last one, with calendar workout edits off. */
    private fun TestScope.disabled(): CalendarWorkoutEditService {
        val services =
            AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler), false)
        return CalendarWorkoutEditService(AthleteSession(testClient(server), OWNER, listOf(OWNER), services))
    }

    private suspend fun CalendarWorkoutEditService.ready(
        eventId: Long,
        date: LocalDate,
        destination: LocalDate?,
    ): LoosePreview = assertIs<LoosePreviewResult.Ready>(preview(eventId, date, destination)).preview

    private fun planEvent(day: LocalDate): LooseCalendar.Event =
        LooseCalendar.Event(70, day, "Long Run", "- Long 14km", planFolderId = 7, planWorkoutId = 70)

    private val swapPut = "PUT /athlete/$OWNER/events/61"

    private fun addPartner() = calendar.events.add(LooseCalendar.Event(61, wednesday, "Tempo", "- T 5km 4:05/km-4:15/km Pace"))

    private fun writes() = server.writes().map { "${it.method} ${it.path}" }

    private val put = "PUT /athlete/$OWNER/events/${LooseCalendar.EVENT_ID}"

    private suspend fun CalendarWorkoutEditService.ready(destination: LocalDate?): LoosePreview =
        assertIs<LoosePreviewResult.Ready>(preview(LooseCalendar.EVENT_ID, tuesday, destination)).preview

    @Test
    fun `a move is one PUT of the event's date alone, at its time of day, read back, nothing else written`() =
        runTest {
            val edits = service()
            calendar.event.time = "07:30:00"
            val preview = edits.ready(wednesday)
            assertEquals(emptyList(), preview.check.hardBlocks)
            assertEquals(emptyList(), writes())

            assertIs<LooseSaveResult.Success>(edits.save(preview))

            assertEquals(listOf(put), writes())
            val body = Json.parseToJsonElement(calendar.datesSent.single().second).jsonObject
            assertEquals(mapOf("start_date_local" to "\"${wednesday}T07:30:00\""), body.mapValues { it.value.toString() })
            assertEquals(wednesday, calendar.event.date)
            assertEquals(LooseCalendar.FAST_EASY, calendar.event.description)
            assertEquals(emptyMap(), store.load().plans)
            assertEquals(MoveEntryStatus.Enabled, edits.entryStatus(LooseCalendar.EVENT_ID, wednesday))
        }

    @Test
    fun `a deletion is one removal of the event by id, read back gone`() =
        runTest {
            val edits = service()
            val preview = edits.ready(null)
            assertTrue(preview.delete)

            assertIs<LooseSaveResult.Success>(edits.save(preview))

            assertEquals(listOf("DELETE /athlete/$OWNER/events/${LooseCalendar.EVENT_ID}"), writes())
            assertTrue(server.writes().single().let { it.query.isEmpty() && it.body.isEmpty() })
            assertTrue(calendar.events.none { it.id == LooseCalendar.EVENT_ID })
        }

    @Test
    fun `each hard block stops the save with nothing sent`() =
        runTest {
            // Onto a race day.
            var edits = service()
            calendar.events += LooseCalendar.Event(50, wednesday, "Spring 10K", null, category = "RACE_A")
            assertBlocked(edits, wednesday, "Race day (Spring 10K)")
            // Onto a plan workout's day.
            server = FakeIntervalsServer()
            edits = service()
            calendar.events += LooseCalendar.Event(51, wednesday, "Long Run", "- Long 16km", planFolderId = 7, planWorkoutId = 70)
            assertBlocked(edits, wednesday, LooseEdits.PLAN_SWAP)
            // Onto a day before today.
            server = FakeIntervalsServer()
            edits = service()
            assertBlocked(edits, today.minusDays(1), MoveCheck.PAST)
            // A race-classified workout is fixed.
            server = FakeIntervalsServer()
            edits = service()
            calendar.event.name = "Race: 10K"
            assertBlocked(edits, wednesday, MoveCheck.RACE_FIXED)
            assertBlocked(edits, null, MoveCheck.RACE_FIXED)
        }

    private suspend fun assertBlocked(
        edits: CalendarWorkoutEditService,
        destination: LocalDate?,
        block: String,
    ) {
        val preview = edits.ready(destination)
        assertEquals(listOf(block), preview.check.hardBlocks)
        assertEquals(emptyList(), preview.warnings)
        assertEquals(LooseSaveResult.NotWritable(block), edits.save(preview))
        assertEquals(emptyList(), writes())
    }

    @Test
    fun `today stays once the athlete has run, and nothing is offered without their time zone`() =
        runTest {
            var edits = service(LooseCalendar(server, OWNER, today, ranToday = true))
            calendar.event.date = today
            assertEquals(
                MoveEntryStatus.Disabled(MoveCheck.RAN_TODAY),
                edits.entryStatus(LooseCalendar.EVENT_ID, today),
            )
            val moved = assertIs<LoosePreviewResult.Ready>(edits.preview(LooseCalendar.EVENT_ID, today, wednesday)).preview
            assertEquals(listOf(MoveCheck.RAN_TODAY), moved.check.hardBlocks)
            // Onto today, from another day, too.
            calendar.event.date = tuesday
            assertEquals(listOf(MoveCheck.RAN_TODAY), edits.ready(today).check.hardBlocks)

            server = FakeIntervalsServer()
            edits = service(LooseCalendar(server, OWNER, today, timezone = "Nowhere/Unknown"))
            assertEquals(
                MoveEntryStatus.Disabled(CalendarWorkoutEditService.NO_TIME_ZONE),
                edits.entryStatus(LooseCalendar.EVENT_ID, tuesday),
            )
            assertEquals(listOf(MoveCheck.NO_TIME_ZONE), edits.ready(wednesday).check.hardBlocks)
            assertEquals(listOf(LooseEdits.NO_TIME_ZONE_DELETE), edits.ready(null).check.hardBlocks)
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `a move onto an away day warns, and Save still writes`() =
        runTest {
            val edits = service(away = listOf(AwayPeriodRecord("$wednesday", "$wednesday", note = "Conference")))
            val preview = edits.ready(wednesday)

            assertEquals(emptyList(), preview.check.hardBlocks)
            assertEquals(listOf(MoveCheck.UNAVAILABLE_DAY), preview.warnings.map { it.problem })
            assertTrue("Easy Run" in preview.warnings.single().reason, preview.warnings.single().reason)
            assertIs<LooseSaveResult.Success>(edits.save(preview))
            // Off the away day again, nothing new is found.
            val back = assertIs<LoosePreviewResult.Ready>(edits.preview(LooseCalendar.EVENT_ID, wednesday, tuesday)).preview
            assertEquals(emptyList(), back.warnings)
        }

    @Test
    fun `a second run moved onto an away day warns although another run already falls on it`() =
        runTest {
            val thursday = wednesday.plusDays(1)
            val edits = service(away = listOf(AwayPeriodRecord("$wednesday", "$thursday", note = "Conference")))
            calendar.events += LooseCalendar.Event(62, wednesday, "Shakeout", "- Easy 5km ${calendar.easyBand} Pace")

            val preview = edits.ready(thursday)

            assertEquals(listOf(MoveCheck.UNAVAILABLE_DAY), preview.warnings.map { it.problem })
            assertEquals(setOf(LooseCalendar.EVENT_ID), preview.warnings.single().workoutIds)
        }

    @Test
    fun `a quality session moved next to a long run warns of back-to-back hard days`() =
        runTest {
            val edits = service()
            val saturday = tuesday.plusDays(4)
            calendar.event.name = "Tempo"
            calendar.event.description =
                "- Warm up 2km ${calendar.easyBand} Pace\n- T 6km 4:05/km-4:15/km Pace\n- Cool down 2km ${calendar.easyBand} Pace"
            calendar.events += LooseCalendar.Event(60, saturday, "Long Run", "- Long 14km ${calendar.easyBand} Pace")

            val preview = edits.ready(saturday.minusDays(1))

            assertTrue("Back-to-back hard days" in preview.warnings.map { it.problem }, "${preview.warnings}")
            assertEquals(emptyList(), edits.ready(wednesday).warnings.filter { it.problem == "Back-to-back hard days" })
        }

    @Test
    fun `a stale preview sends nothing and comes back checked again`() =
        runTest {
            val edits = service()
            val preview = edits.ready(wednesday)
            calendar.event.description = "- Easy 6km ${calendar.easyBand} Pace"

            val stale = assertIs<LooseSaveResult.Stale>(edits.save(preview))

            assertEquals(emptyList(), writes())
            assertEquals(wednesday.toKotlinLocalDate(), stale.refreshedPreview.destination)
            assertIs<LooseSaveResult.Success>(edits.save(stale.refreshedPreview))
            assertEquals(wednesday, calendar.event.date)
        }

    @Test
    fun `a PUT that landed then failed is read once and restored, as is a lost answer`() =
        runTest {
            for (outcome in listOf(Put.FAIL_APPLIED, Put.LOST_APPLIED)) {
                server = FakeIntervalsServer()
                val edits = service()
                val preview = edits.ready(wednesday)
                calendar.failEveryAttempt(outcome)

                val failure = assertIs<LooseSaveResult.Failure>(edits.save(preview))

                assertEquals(put, failure.failedCall)
                assertTrue("Restored event ${LooseCalendar.EVENT_ID}" in failure.message, failure.message)
                assertEquals(tuesday, calendar.event.date)
                // Every attempt of the move, then the one restore of its date.
                assertEquals(List(IntervalsClient.MAX_ATTEMPTS + 1) { put }, writes())
                assertTrue(
                    calendar.datesSent
                        .last()
                        .second
                        .contains("\"${tuesday}T00:00:00\""),
                )
            }
        }

    @Test
    fun `a failed PUT that did not land is not restored, nor one moved since, nor one the read cannot find`() =
        runTest {
            var edits = service()
            var preview = edits.ready(wednesday)
            calendar.failEveryAttempt(Put.FAIL_IGNORED)
            var failure = assertIs<LooseSaveResult.Failure>(edits.save(preview))
            assertTrue("was not moved" in failure.message, failure.message)
            assertEquals(List(IntervalsClient.MAX_ATTEMPTS) { put }, writes())

            // Landed, then moved again by someone else before the restore's read: left as it is.
            server = FakeIntervalsServer()
            edits = service()
            preview = edits.ready(wednesday)
            calendar.failEveryAttempt(Put.FAIL_APPLIED)
            calendar.gets += { true }
            calendar.gets += { cal ->
                cal.event.date = wednesday.plusDays(1)
                true
            }
            failure = assertIs<LooseSaveResult.Failure>(edits.save(preview))
            assertTrue("changed since it was written" in failure.message, failure.message)
            assertEquals(List(IntervalsClient.MAX_ATTEMPTS) { put }, writes())

            // The read fails: it could not tell, and nothing is sent blindly.
            server = FakeIntervalsServer()
            edits = service()
            preview = edits.ready(wednesday)
            calendar.failEveryAttempt(Put.LOST_APPLIED)
            calendar.gets += { true }
            calendar.gets += { false }
            failure = assertIs<LooseSaveResult.Failure>(edits.save(preview))
            assertTrue("Couldn't tell whether event" in failure.message, failure.message)
            assertEquals(List(IntervalsClient.MAX_ATTEMPTS) { put }, writes())
        }

    @Test
    fun `a move that reads back otherwise is restored while it holds the move`() =
        runTest {
            val edits = service()
            val preview = edits.ready(wednesday)
            // intervals.icu took the date but dropped the text.
            calendar.gets += { true }
            calendar.gets += { cal ->
                cal.event.description = "- Easy 8km"
                true
            }

            val failure = assertIs<LooseSaveResult.Failure>(edits.save(preview))

            assertTrue("did not read back as written" in failure.message && "Restored" in failure.message, failure.message)
            assertEquals(tuesday, calendar.event.date)
            assertEquals(listOf(put, put), writes())
        }

    @Test
    fun `deleting an event already gone sends nothing, and a lost removal that landed reads back gone`() =
        runTest {
            var edits = service()
            var preview = edits.ready(null)
            calendar.events.removeAll { it.id == LooseCalendar.EVENT_ID }
            assertEquals(LooseSaveResult.NotWritable(CalendarWorkoutEditService.GONE), edits.save(preview))
            assertEquals(emptyList(), writes())

            server = FakeIntervalsServer()
            edits = service()
            preview = edits.ready(null)
            repeat(IntervalsClient.MAX_ATTEMPTS) { calendar.deletes += Put.LOST_APPLIED }
            assertIs<LooseSaveResult.Success>(edits.save(preview))

            server = FakeIntervalsServer()
            edits = service()
            preview = edits.ready(null)
            repeat(IntervalsClient.MAX_ATTEMPTS) { calendar.deletes += Put.FAIL_IGNORED }
            val failure = assertIs<LooseSaveResult.Failure>(edits.save(preview))
            assertTrue("still on your calendar" in failure.message, failure.message)
            assertEquals(List(IntervalsClient.MAX_ATTEMPTS) { "DELETE /athlete/$OWNER/events/${LooseCalendar.EVENT_ID}" }, writes())
        }

    @Test
    fun `two loose workouts swap their dates, and a failed second PUT restores the first`() =
        runTest {
            var edits = service()
            calendar.events += LooseCalendar.Event(61, wednesday, "Tempo", "- T 5km 4:05/km-4:15/km Pace")
            var preview = edits.ready(wednesday)
            assertEquals(listOf(LooseCalendar.EVENT_ID, 61L), preview.changes.map { it.workoutId })
            assertIs<LooseSaveResult.Success>(edits.save(preview))
            assertEquals(wednesday, calendar.event.date)
            assertEquals(tuesday, calendar.events.single { it.id == 61L }.date)
            assertEquals(listOf(put, "PUT /athlete/$OWNER/events/61"), writes())

            server = FakeIntervalsServer()
            edits = service()
            calendar.events += LooseCalendar.Event(61, wednesday, "Tempo", "- T 5km 4:05/km-4:15/km Pace")
            preview = edits.ready(wednesday)
            calendar.puts += Put.OK
            calendar.puts += Put.REJECT
            val failure = assertIs<LooseSaveResult.Failure>(edits.save(preview))
            assertEquals("PUT /athlete/$OWNER/events/61", failure.failedCall)
            assertEquals(tuesday, calendar.event.date)
            assertEquals(wednesday, calendar.events.single { it.id == 61L }.date)
            assertEquals(listOf(put, "PUT /athlete/$OWNER/events/61", put), writes())
        }

    @Test
    fun `beside an applied plan only the loose event is written, the plan and its record untouched`() =
        runTest {
            val plan = LooseCalendar.Plan(40, mondayOnOrBefore(today), listOf(Triple(12, "Long Run", "- Long 14km")))
            val record = PlanRecord(40, OWNER, OWNER, "DANIELS")
            val edits = service(LooseCalendar(server, OWNER, today, plan = plan), plans = mapOf("40" to record))

            assertIs<LooseSaveResult.Success>(edits.save(edits.ready(wednesday)))

            assertEquals(listOf(put), writes())
            assertEquals(mapOf("40" to record), store.load().plans)
        }

    @Test
    fun `T1 a block that appears after the preview is refused at save, and any other change on the day is stale`() =
        runTest {
            var edits = service()
            var preview = edits.ready(wednesday)
            calendar.events += LooseCalendar.Event(50, wednesday, "Spring 10K", null, category = "RACE_A")
            assertEquals(LooseSaveResult.NotWritable("Race day (Spring 10K)"), edits.save(preview))

            server = FakeIntervalsServer()
            edits = service()
            preview = edits.ready(wednesday)
            calendar.events += planEvent(wednesday)
            assertEquals(LooseSaveResult.NotWritable(LooseEdits.PLAN_SWAP), edits.save(preview))

            server = FakeIntervalsServer()
            edits = service()
            preview = edits.ready(wednesday)
            calendar.events += LooseCalendar.Event(52, wednesday, "Physio at 6", null, type = null, category = "NOTE")
            assertIs<LooseSaveResult.Stale>(edits.save(preview))
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `LEC-1 a swap's partner is held to the blocks of the workout's own day, at preview and at save`() =
        runTest {
            var edits = service()
            addPartner()
            calendar.events += LooseCalendar.Event(53, tuesday, "Parkrun race", "- 5km")
            assertEquals(
                listOf("Swapping would put Tempo on a race day (Parkrun race, Tue 9 Mar); move this workout to a free day instead."),
                edits.ready(wednesday).check.hardBlocks,
            )

            server = FakeIntervalsServer()
            edits = service()
            addPartner()
            val preview = edits.ready(wednesday)
            assertEquals(emptyList(), preview.check.hardBlocks)
            calendar.events += planEvent(tuesday)
            assertEquals(
                LooseSaveResult.NotWritable(
                    "Swapping would put Tempo on Tue 9 Mar, which holds a plan workout; move this workout to a free day instead.",
                ),
                edits.save(preview),
            )
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `LEC-2 a race that began days before the destination and still covers it blocks the move`() =
        runTest {
            val edits = service()
            calendar.events +=
                LooseCalendar.Event(
                    54,
                    tuesday.minusDays(1),
                    "Trail weekend",
                    null,
                    category = "RACE_A",
                    end = "${wednesday.plusDays(1)}T00:00:00",
                )

            val preview = edits.ready(wednesday)

            assertEquals(listOf("Race day (Trail weekend)"), preview.check.hardBlocks)
            assertEquals(LooseSaveResult.NotWritable("Race day (Trail weekend)"), edits.save(preview))
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `T2 with edits off, save refuses a preview made where they were on, sending nothing`() =
        runTest {
            val preview = service().ready(wednesday)

            assertEquals(LooseSaveResult.NotWritable(CalendarWorkoutEditService.COMING_SOON), disabled().save(preview))
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `T3 a plan workout whose link a move dropped is never a calendar workout, and blocks a move onto its day`() =
        runTest {
            val plan = LooseCalendar.Plan(40, mondayOnOrBefore(today), listOf(Triple(12, "Long Run", "- Long 14km")))
            val record = PlanRecord(40, OWNER, OWNER, "DANIELS", movedEvents = mapOf(MAPPED to MovedEventRecord(plan.workoutId(0), OWNER)))
            val edits = service(LooseCalendar(server, OWNER, today, plan = plan), plans = mapOf("40" to record))
            val mapped = calendar.events.single { it.id == MAPPED }
            mapped.planFolderId = null
            mapped.planWorkoutId = null
            val saturday = mapped.date

            assertEquals(MoveEntryStatus.Disabled(LooseEdits.NOT_LOOSE), edits.entryStatus(MAPPED, saturday))
            val own = edits.ready(MAPPED, saturday, saturday.plusDays(1))
            assertEquals(listOf(LooseEdits.NOT_LOOSE), own.check.hardBlocks)
            assertEquals(LooseSaveResult.NotWritable(LooseEdits.NOT_LOOSE), edits.save(own))
            assertEquals(listOf(LooseEdits.PLAN_SWAP), edits.ready(saturday).check.hardBlocks)
            assertEquals(emptyList(), writes())
        }

    @Test
    fun `T5 a swap whose first PUT fails never sends the second, and one whose second landed then failed restores both, last first`() =
        runTest {
            var edits = service()
            addPartner()
            var preview = edits.ready(wednesday)
            calendar.failEveryAttempt(Put.FAIL_IGNORED)
            assertIs<LooseSaveResult.Failure>(edits.save(preview))
            assertEquals(List(IntervalsClient.MAX_ATTEMPTS) { put }, writes())
            assertEquals(wednesday, calendar.events.single { it.id == 61L }.date)

            server = FakeIntervalsServer()
            edits = service()
            addPartner()
            preview = edits.ready(wednesday)
            calendar.puts += Put.OK
            calendar.failEveryAttempt(Put.FAIL_APPLIED)
            val failure = assertIs<LooseSaveResult.Failure>(edits.save(preview))
            assertEquals(swapPut, failure.failedCall)
            assertEquals(listOf(put) + List(IntervalsClient.MAX_ATTEMPTS) { swapPut } + listOf(swapPut, put), writes())
            assertEquals(tuesday, calendar.event.date)
            assertEquals(wednesday, calendar.events.single { it.id == 61L }.date)
        }

    @Test
    fun `T6 a restore that fails, an event linked since and a read-back that fails are each said, never resent`() =
        runTest {
            var edits = service()
            var preview = edits.ready(wednesday)
            calendar.failEveryAttempt(Put.FAIL_APPLIED)
            calendar.puts += Put.REJECT
            var failure = assertIs<LooseSaveResult.Failure>(edits.save(preview))
            assertTrue("Restoring event ${LooseCalendar.EVENT_ID} (Easy Run) failed" in failure.message, failure.message)
            assertEquals(wednesday, calendar.event.date)
            assertEquals(List(IntervalsClient.MAX_ATTEMPTS + 1) { put }, writes())

            // Still on the new date, but a plan has linked it since: not this move's to undo.
            server = FakeIntervalsServer()
            edits = service()
            preview = edits.ready(wednesday)
            calendar.failEveryAttempt(Put.FAIL_APPLIED)
            calendar.gets += { true }
            calendar.gets += { cal ->
                cal.event.planFolderId = 7
                cal.event.planWorkoutId = 70
                true
            }
            failure = assertIs<LooseSaveResult.Failure>(edits.save(preview))
            assertTrue("changed since it was written" in failure.message, failure.message)
            assertEquals(List(IntervalsClient.MAX_ATTEMPTS) { put }, writes())

            server = FakeIntervalsServer()
            edits = service()
            preview = edits.ready(wednesday)
            calendar.gets += { true }
            calendar.gets += { false }
            failure = assertIs<LooseSaveResult.Failure>(edits.save(preview))
            assertTrue("unverified" in failure.message, failure.message)
            assertEquals(listOf(put), writes())
            assertEquals(wednesday, calendar.event.date)
        }

    private val delete = "DELETE /athlete/$OWNER/events/${LooseCalendar.EVENT_ID}"

    @Test
    fun `T7 a deletion is read once after it is sent, on every date, and never sent again by the app`() =
        runTest {
            // Lost after it landed: the client's one retry finds it gone (404); the read then says it is.
            var edits = service()
            var preview = edits.ready(null)
            calendar.deletes += Put.LOST_APPLIED
            assertIs<LooseSaveResult.Success>(edits.save(preview))
            assertEquals(listOf(delete, delete), writes())

            server = FakeIntervalsServer()
            edits = service()
            preview = edits.ready(null)
            calendar.gets += { true }
            calendar.gets += { false }
            var failure = assertIs<LooseSaveResult.Failure>(edits.save(preview))
            assertTrue(failure.message.startsWith(CalendarWorkoutEditService.NOT_KNOWN), failure.message)
            assertEquals(listOf(delete), writes())

            server = FakeIntervalsServer()
            edits = service()
            preview = edits.ready(null)
            calendar.deletes += Put.IGNORED
            failure = assertIs<LooseSaveResult.Failure>(edits.save(preview))
            assertEquals(CalendarWorkoutEditService.STILL_THERE, failure.message)
            assertEquals(listOf(delete), writes())

            // Moved a week out since: still on the calendar, not gone.
            server = FakeIntervalsServer()
            edits = service()
            preview = edits.ready(null)
            repeat(IntervalsClient.MAX_ATTEMPTS) { calendar.deletes += Put.FAIL_IGNORED }
            calendar.gets += { true }
            calendar.gets += { cal ->
                cal.event.date = tuesday.plusWeeks(1)
                true
            }
            failure = assertIs<LooseSaveResult.Failure>(edits.save(preview))
            assertTrue("still on your calendar" in failure.message, failure.message)
            assertEquals(List(IntervalsClient.MAX_ATTEMPTS) { delete }, writes())
        }

    @Test
    fun `T8 an event with an end moves both by the same days at their times, and reads back as written`() =
        runTest {
            val edits = service()
            calendar.event.time = "07:30:00"
            calendar.event.end = "${tuesday}T08:30:00"

            assertIs<LooseSaveResult.Success>(edits.save(edits.ready(wednesday)))

            val body = Json.parseToJsonElement(calendar.datesSent.single().second).jsonObject
            assertEquals(
                mapOf("start_date_local" to "\"${wednesday}T07:30:00\"", "end_date_local" to "\"${wednesday}T08:30:00\""),
                body.mapValues { it.value.toString() },
            )
            assertEquals("${wednesday}T08:30:00", calendar.event.end)
        }

    @Test
    fun `T13 a move cancelled during its PUT restores the event before the lock goes`() =
        runTest {
            val edits = service()
            val preview = edits.ready(wednesday)
            calendar.releasePut = CompletableDeferred()

            val pending = async { edits.save(preview) }
            calendar.putStarted.await()
            pending.cancel()
            pending.join()

            assertEquals(tuesday, calendar.event.date)
            assertEquals(listOf(put, put), writes())
            assertTrue("\"${tuesday}T00:00:00\"" in calendar.datesSent.last().second)
            assertTrue(OWNER !in session.writes.inFlight.value)
        }

    @Test
    fun `T13 another athlete selected during a swap restores its first PUT and never sends the second`() =
        runTest {
            val edits = service(coached = listOf(COACHED))
            addPartner()
            val preview = edits.ready(wednesday)
            val release = CompletableDeferred<Unit>()
            calendar.releasePut = release

            val pending = async { edits.save(preview) }
            calendar.putStarted.await()
            session.select(COACHED)
            release.complete(Unit)

            val failure = assertIs<LooseSaveResult.Failure>(pending.await())
            assertTrue(CalendarWorkoutEditService.SWITCHED in failure.message && "Restored" in failure.message, failure.message)
            assertEquals(listOf(put, put), writes())
            assertEquals(tuesday, calendar.event.date)
            assertEquals(wednesday, calendar.events.single { it.id == 61L }.date)
        }

    @Test
    fun `with calendar workout edits off, as in the browser, nothing is offered or sent`() =
        runTest {
            val edits = service(edits = false)

            assertEquals(
                MoveEntryStatus.Disabled(CalendarWorkoutEditService.COMING_SOON),
                edits.entryStatus(LooseCalendar.EVENT_ID, tuesday),
            )
            assertEquals(
                LoosePreviewResult.Disabled(CalendarWorkoutEditService.COMING_SOON),
                edits.preview(LooseCalendar.EVENT_ID, tuesday, wednesday),
            )
            assertEquals(emptyList(), server.requests)
        }

    private companion object {
        const val OWNER = "i10"
        const val COACHED = "i11"

        /** The applied plan's first event, as LooseCalendar numbers it. */
        const val MAPPED = 9200L
    }
}
