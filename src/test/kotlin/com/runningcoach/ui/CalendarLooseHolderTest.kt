package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.CalendarWorkoutEditService
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.data.MovedEventRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.LooseEdits
import com.runningcoach.domain.MoveCheck
import com.runningcoach.domain.MoveWeekVolume
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.LooseCalendar
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.testClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.DayOfWeek
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The calendar drawer's move and deletion of a calendar workout that is not part of a plan (DOMAIN "Moving and deleting
 * calendar workouts") on [LooseCalendar]: its entry, picker, drop, preview, Cancel and Esc, and Save, each write through
 * [CalendarWorkoutEditService]. Synthetic athletes only.
 */
class CalendarLooseHolderTest {
    private fun CalendarHolder.chooseLooseDate(date: java.time.LocalDate) = chooseLooseDate(date.toKotlinLocalDate())

    private fun CalendarHolder.drop(
        entry: DayEntry,
        date: java.time.LocalDate,
    ) = drop(entry, date.toKotlinLocalDate())

    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val today = PlanFixtures.TODAY
    private val clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
    private val tuesday = mondayOnOrBefore(today).plusWeeks(1).with(DayOfWeek.TUESDAY)
    private val wednesday = tuesday.plusDays(1)
    private lateinit var calendar: LooseCalendar
    private var moved = 0
    private var deleted = 0

    private lateinit var session: AthleteSession

    private suspend fun TestScope.loaded(
        edits: Boolean = true,
        plan: LooseCalendar.Plan? = null,
        plans: Map<String, PlanRecord> = emptyMap(),
        prepare: (LooseCalendar) -> Unit = {},
    ): CalendarHolder {
        calendar = LooseCalendar(server, OWNER, today, plan = plan)
        calendar.event.distanceM = 8000.0
        prepare(calendar)
        val store = PreferencesStore(dir.resolve("preferences.json"))
        store.update { it.copy(ownerAthleteId = OWNER, athletes = mapOf(OWNER to calendar.settings), plans = plans) }
        val services =
            AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler), edits)
        session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
        val holder = testCalendarHolder(session, backgroundScope, onDeleted = { deleted++ }, onMoved = { moved++ })
        holder.refresh().join()
        return holder
    }

    private fun CalendarHolder.loose(): DayEntry =
        state.value.weeks
            .flatMap { w -> w.days.flatMap { it.entries } }
            .single { it.event?.id == LooseCalendar.EVENT_ID }

    /** Opens the loose workout's drawer and waits until its actions are checked. */
    private suspend fun CalendarHolder.opened(): LooseState {
        select(loose())
        return state.first { it.loose?.status != null }.loose!!
    }

    @Test
    fun `a calendar workout offers Move to and Delete workout, never the plan's move or deletion`() =
        runTest {
            val holder = loaded()
            val entry = holder.loose()

            assertTrue(holder.looseWorkout(entry) && holder.draggable(entry))
            assertTrue(!holder.movable(entry) && !holder.deletable(entry))
            val loose = holder.opened()
            assertEquals(MoveEntryStatus.Enabled, loose.status)
            assertNull(holder.state.value.move)
            assertNull(holder.state.value.delete)
            assertEquals(emptyList(), server.writes())
        }

    @Test
    fun `the picker previews a move, Save writes it and says so, and the analysis is marked out of date`() =
        runTest {
            val holder = loaded()
            holder.opened()
            holder.openLoosePicker()
            assertTrue(
                holder.state.value.loose!!
                    .picking,
            )

            holder.chooseLooseDate(wednesday)!!.join()
            val preview =
                assertNotNull(
                    holder.state.value.loose
                        ?.preview,
                )
            assertEquals(listOf(wednesday.toKotlinLocalDate()), preview.changes.map { it.to })
            holder.saveLoose()!!.join()

            val loose = assertNotNull(holder.state.value.loose)
            assertEquals(MOVED_AND_VERIFIED, loose.outcome)
            assertTrue(loose.verified && loose.preview == null && !loose.saving)
            assertEquals(wednesday.toKotlinLocalDate(), loose.date)
            assertEquals(
                listOf(wednesday.toKotlinLocalDate()),
                shownLooseMove(loose, holder.state.value.weeks, holder::draggable).map { it.to },
            )
            holder.refresh().join()
            assertTrue(shownLooseMove(holder.state.value.loose, holder.state.value.weeks, holder::draggable).isEmpty())
            assertEquals(wednesday, calendar.event.date)
            assertEquals(1, moved)
            assertEquals(0, deleted)
        }

    @Test
    fun `Delete workout previews the deletion, and Delete removes the event`() =
        runTest {
            val holder = loaded()
            holder.opened()

            holder.openLooseDelete()!!.join()
            val preview =
                assertNotNull(
                    holder.state.value.loose
                        ?.preview,
                )
            assertTrue(preview.delete)
            holder.saveLoose()!!.join()

            assertEquals(
                WORKOUT_DELETED,
                holder.state.value.loose
                    ?.outcome,
            )
            // Gone, it offers no more move or deletion.
            assertTrue(
                holder.state.value.loose
                    ?.deleted == true,
            )
            assertNull(holder.openLooseDelete())
            assertNull(holder.chooseLooseDate(wednesday))
            assertTrue(calendar.events.none { it.id == LooseCalendar.EVENT_ID })
            assertEquals(1, deleted)
            assertEquals(0, moved)
        }

    @Test
    fun `a drop previews the move, and Esc or Cancel closes it with nothing sent`() =
        runTest {
            val holder = loaded()

            holder.drop(holder.loose(), wednesday)!!.join()
            assertNotNull(
                holder.state.value.loose
                    ?.preview,
            )
            holder.escape()
            assertNull(
                holder.state.value.loose
                    ?.preview,
            )
            assertNotNull(holder.state.value.selection)

            holder.chooseLooseDate(wednesday)!!.join()
            holder.cancelLoose()
            assertTrue(
                holder.state.value.loose
                    ?.open == false,
            )
            assertEquals(emptyList(), server.writes())
        }

    @Test
    fun `a stale preview comes back checked again with its note`() =
        runTest {
            val holder = loaded()
            holder.opened()
            holder.chooseLooseDate(wednesday)!!.join()
            calendar.event.name = "Easy Run (edited)"

            holder.saveLoose()!!.join()

            val loose = assertNotNull(holder.state.value.loose)
            assertEquals(STALE_DELETE, loose.notice)
            assertEquals("Easy Run (edited)", loose.preview?.title)
            assertEquals(emptyList(), server.writes())
        }

    @Test
    fun `a hard block shows in the preview and keeps Save off`() =
        runTest {
            val holder = loaded()
            calendar.events += LooseCalendar.Event(70, wednesday, "Long Run", "- Long 14km", planFolderId = 4, planWorkoutId = 40)
            holder.opened()

            holder.chooseLooseDate(wednesday)!!.join()

            val loose = assertNotNull(holder.state.value.loose)
            assertEquals(listOf(LooseEdits.PLAN_SWAP), loose.preview?.check?.hardBlocks)
            assertTrue(!loose.canSave)
            assertNull(holder.saveLoose())
        }

    @Test
    fun `T4 T10 the week lines follow the chips' planned distance for a move, a swap and a deletion`() =
        runTest {
            val nextTuesday = tuesday.plusWeeks(1)
            val holder =
                loaded {
                    it.events +=
                        LooseCalendar.Event(61, nextTuesday, "Tempo", "- T 5km 4:05/km-4:15/km Pace", distanceM = 6000.0)
                }
            val (week, next) = mondayOnOrBefore(tuesday).toKotlinLocalDate() to mondayOnOrBefore(nextTuesday).toKotlinLocalDate()
            holder.opened()
            val volumes = {
                looseWeekVolumes(
                    holder.state.value.weeks,
                    assertNotNull(
                        holder.state.value.loose
                            ?.preview,
                    ),
                )
            }

            holder.chooseLooseDate(nextTuesday.plusDays(1))!!.join()
            assertEquals(listOf(MoveWeekVolume(week, 8000.0, 0.0), MoveWeekVolume(next, 6000.0, 14000.0)), volumes())

            holder.chooseLooseDate(nextTuesday)!!.join()
            assertEquals(
                2,
                holder.state.value.loose
                    ?.preview
                    ?.changes
                    ?.size,
            )
            assertEquals(listOf(MoveWeekVolume(week, 8000.0, 6000.0), MoveWeekVolume(next, 6000.0, 8000.0)), volumes())

            holder.cancelLoose()
            holder.openLooseDelete()!!.join()
            assertEquals(listOf(MoveWeekVolume(week, 8000.0, 0.0)), volumes())
        }

    @Test
    fun `T3 a plan workout whose link a move dropped is not a calendar workout in the drawer`() =
        runTest {
            val plan = LooseCalendar.Plan(40, mondayOnOrBefore(today), listOf(Triple(12, "Long Run", "- Long 14km")), otherFolder = 41)
            val record = PlanRecord(40, OWNER, OWNER, "DANIELS", movedEvents = mapOf(MAPPED to MovedEventRecord(plan.workoutId(0), OWNER)))
            val holder =
                loaded(plan = plan, plans = mapOf("40" to record)) { cal ->
                    cal.events.single { it.id == MAPPED }.apply {
                        planFolderId = null
                        planWorkoutId = null
                    }
                }
            val entry =
                holder.state.value.weeks
                    .flatMap { w -> w.days.flatMap { it.entries } }
                    .single { it.event?.id == MAPPED }

            assertTrue(!holder.looseWorkout(entry))
            holder.select(entry)
            assertNull(holder.state.value.loose)
            // The loose workout beside it is still one.
            assertTrue(holder.looseWorkout(holder.loose()))

            // With another plan selected the applied plan's map still claims it (RR-1): neither loose nor movable, so not
            // draggable, and its drawer offers no calendar workout actions.
            holder.selectFolder(41).join()
            assertEquals(41L, holder.state.value.selectedFolderId)
            assertTrue(!holder.looseWorkout(entry) && !holder.draggable(entry))
            holder.select(entry)
            assertNull(holder.state.value.loose)
        }

    @Test
    fun `RR-3 the picker refuses a typed date outside its range naming both ends with their years`() =
        runTest {
            val loose = loaded().opened()

            assertEquals(
                "Choose a date from Wed 3 Mar 2027 to Fri 3 Mar 2028.",
                loose.refusal(today.plusYears(2).toKotlinLocalDate(), today.toKotlinLocalDate()),
            )
            assertEquals(MoveCheck.PAST, loose.refusal(today.minusDays(1).toKotlinLocalDate(), today.toKotlinLocalDate()))
        }

    @Test
    fun `T11 a failed save shows its message and marks the analysis out of date, a refused or busy one neither`() =
        runTest {
            var holder = loaded()
            holder.opened()
            holder.chooseLooseDate(wednesday)!!.join()
            calendar.failEveryAttempt(LooseCalendar.Put.FAIL_APPLIED)
            holder.saveLoose()!!.join()
            var loose = assertNotNull(holder.state.value.loose)
            assertTrue(loose.error.orEmpty().contains("Restored"), loose.error)
            assertTrue(!loose.saving && loose.preview == null && !loose.verified)
            assertEquals(1, moved)

            holder.chooseLooseDate(wednesday)!!.join()
            calendar.events += LooseCalendar.Event(50, wednesday, "Spring 10K", null, category = "RACE_A")
            holder.saveLoose()!!.join()
            loose = assertNotNull(holder.state.value.loose)
            assertEquals("Race day (Spring 10K)", loose.error)
            assertEquals(1, moved)

            calendar.events.removeAll { it.id == 50L }
            holder.chooseLooseDate(wednesday)!!.join()
            val gate = CompletableDeferred<Unit>()
            backgroundScope.launch { session.writes.runOrBusy(OWNER, Unit) { gate.await() } }
            testScheduler.runCurrent()
            holder.saveLoose()!!.join()
            loose = assertNotNull(holder.state.value.loose)
            assertEquals(CHANGE_BUSY, loose.error)
            // A Busy save may have lost the calendar under it, so the preview is dropped (A-D47).
            assertTrue(!loose.saving && loose.preview == null)
            assertEquals(1, moved)
            gate.complete(Unit)
        }

    @Test
    fun `in the browser the actions are shown as coming soon and nothing is read for them`() =
        runTest {
            val holder = loaded(edits = false)

            val loose = holder.opened()

            assertEquals(MoveEntryStatus.Disabled(CalendarWorkoutEditService.COMING_SOON), loose.status)
            holder.openLoosePicker()
            assertNull(holder.openLooseDelete())
            assertTrue(
                holder.state.value.loose
                    ?.open == false,
            )
        }

    private companion object {
        const val OWNER = "i10"

        /** The applied plan's first event, as LooseCalendar numbers it. */
        const val MAPPED = 9200L
    }
}
