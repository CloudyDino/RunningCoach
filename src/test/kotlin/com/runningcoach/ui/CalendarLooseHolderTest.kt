package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.CalendarWorkoutEditService
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.data.DisplayPrefs
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.LooseEdits
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.LooseCalendar
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.testClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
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

    private suspend fun TestScope.loaded(
        units: String = "MILES",
        edits: Boolean = true,
    ): CalendarHolder {
        calendar = LooseCalendar(server, OWNER, today)
        calendar.event.distanceM = 8000.0
        val store = PreferencesStore(dir.resolve("preferences.json"))
        store.update {
            it.copy(
                ownerAthleteId = OWNER,
                athletes = mapOf(OWNER to calendar.settings),
                display = DisplayPrefs(units = units),
            )
        }
        val services =
            AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler), edits)
        val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
        val holder = CalendarHolder(session, backgroundScope, onDeleted = { deleted++ }, onMoved = { moved++ })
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
            assertEquals(listOf(wednesday), preview.changes.map { it.to })
            holder.saveLoose()!!.join()

            val loose = assertNotNull(holder.state.value.loose)
            assertEquals(MOVED_AND_VERIFIED, loose.outcome)
            assertTrue(loose.verified && loose.preview == null && !loose.saving)
            assertEquals(wednesday, loose.date)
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
    fun `the week's planned distance reads in the athlete's unit`() =
        runTest {
            val holder = loaded(units = "KILOMETRES")
            holder.opened()
            holder.chooseLooseDate(tuesday.plusWeeks(1))!!.join()
            val preview =
                assertNotNull(
                    holder.state.value.loose
                        ?.preview,
                )
            val weeks = looseWeekVolumes(holder.state.value.weeks, preview)

            assertEquals(
                listOf("Week of Mon 8 Mar: 8.0 km → 0.0 km", "Week of Mon 15 Mar: 0.0 km → 8.0 km"),
                weeks.map { weekVolumeLine(it, VolumeUnit.DISTANCE_M, Units.KILOMETRES) },
            )
            assertEquals(
                listOf("Week of Mon 8 Mar: 5.0 mi → 0.0 mi", "Week of Mon 15 Mar: 0.0 mi → 5.0 mi"),
                weeks.map { weekVolumeLine(it, VolumeUnit.DISTANCE_M, Units.MILES) },
            )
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
    }
}
