package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.WorkoutDeleteService
import com.runningcoach.data.DeletedWorkoutRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.domain.MoveCheck
import com.runningcoach.testing.respondJson
import com.runningcoach.ui.MoveCalendar.Companion.COACHED
import com.runningcoach.ui.MoveCalendar.Companion.EVENT_OFFSET
import com.runningcoach.ui.MoveCalendar.Companion.NOTE_ID
import com.runningcoach.ui.MoveCalendar.Companion.OTHER
import com.runningcoach.ui.MoveCalendar.Companion.OTHER_EVENT_ID
import com.runningcoach.ui.MoveCalendar.Companion.OWNER
import com.runningcoach.ui.MoveCalendar.Companion.PLAN
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The calendar holder's deletion of a workout (availability SPEC AC 78–92, 105; SPEC-5) on [MoveCalendar]: the drawer's
 * entry, the check, Cancel and Esc, the confirmation, and a folder workout left behind, every write through
 * [WorkoutDeleteService].
 */
class CalendarDeleteHolderTest {
    @TempDir
    lateinit var dir: Path

    private val calendar by lazy { MoveCalendar(dir) }

    private lateinit var session: AthleteSession

    /** How many times the holder said a confirmation may have removed anything. */
    private var deleted = 0

    private suspend fun TestScope.loaded(): CalendarHolder {
        session = calendar.session()
        val holder = testCalendarHolder(session, backgroundScope, onDeleted = { deleted++ })
        holder.refresh().join()
        return holder
    }

    private fun CalendarState.entries() = weeks.flatMap { w -> w.days.flatMap { it.entries } }

    private fun CalendarHolder.entries() = state.value.entries()

    private fun CalendarHolder.entryOf(workoutId: Long) = entries().single { it.workout?.id == workoutId }

    /** Opens [workoutId]'s drawer and waits until "Delete workout" is checked. */
    private suspend fun CalendarHolder.opened(workoutId: Long): DeleteState {
        select(entryOf(workoutId))
        return state.first { it.delete?.workoutId == workoutId && it.delete?.status != null }.delete!!
    }

    /** Opens the delete check of [workoutId] and waits until it shows. */
    private suspend fun CalendarHolder.checked(workoutId: Long): DeleteState {
        opened(workoutId)
        openDeleteCheck()!!.join()
        return assertNotNull(state.value.delete).also { assertNotNull(it.preview, "$it") }
    }

    @Test
    fun `AC 78 and 79 only a planned workout of the applied plan, today or later, offers Delete workout`() =
        runTest {
            val holder = loaded()

            assertEquals(MoveEntryStatus.Enabled, holder.opened(81).status)
            // A done workout, a note and another plan's workout on this calendar.
            for (entry in listOf(
                holder.entryOf(80),
                holder.entries().single { it.event?.id == NOTE_ID },
                holder.entries().single { it.event?.id == OTHER_EVENT_ID },
            )) {
                holder.select(entry)
                assertNull(holder.state.value.delete, entry.title)
            }
            // A plan selected but not applied.
            holder.selectFolder(OTHER).join()
            holder.entries().filter { it.workout != null }.forEach { assertTrue(!holder.deletable(it), it.title) }
            assertTrue(calendar.server.writes().isEmpty())
        }

    @Test
    fun `AC 81 once the athlete has run today, today's workout shows Delete workout disabled with why`() =
        runTest {
            calendar.runToday = true
            val holder = loaded()

            assertEquals(MoveEntryStatus.Disabled(MoveCheck.RAN_TODAY), holder.opened(85).status)
        }

    @Test
    fun `AC 86 while a move is open no delete check opens`() =
        runTest {
            val holder = loaded()
            holder.opened(81)
            holder.state.first { it.move?.status != null }
            holder.openMovePicker()

            assertNull(holder.openDeleteCheck())
            assertTrue(assertNotNull(holder.state.value.move).open)
        }

    @Test
    fun `AC 87, 88, 91 and 92 the check reads only and shows the week, and Cancel or Esc closes it with nothing sent`() =
        runTest {
            val holder = loaded()

            val check = holder.checked(81)
            val preview = assertNotNull(check.preview)
            assertEquals(calendar.date(3), preview.date.toJavaLocalDate())
            assertEquals(
                calendar.date(0),
                preview.check.weekVolume
                    ?.monday
                    ?.toJavaLocalDate(),
            )
            assertTrue(check.open)
            holder.cancelDelete()
            assertNull(
                holder.state.value.delete
                    ?.preview,
            )
            holder.openDeleteCheck()!!.join()
            holder.escape()
            assertNull(
                holder.state.value.delete
                    ?.preview,
            )
            assertNotNull(holder.state.value.selection, "Esc closed the check, not the drawer")
            assertTrue(calendar.server.writes().isEmpty(), "${calendar.server.writes()}")
        }

    @Test
    fun `AC 93 and 105 a confirmed deletion removes the event then the folder workout, and the grid shows it no more`() =
        runTest {
            val holder = loaded()
            holder.checked(81)

            holder.confirmDelete()!!.join()

            assertEquals(
                WORKOUT_DELETED,
                holder.state.value.delete
                    ?.outcome,
            )
            assertEquals(
                listOf("DELETE /athlete/$OWNER/events/${EVENT_OFFSET + 81}", "DELETE /athlete/$OWNER/workouts/81"),
                calendar.server.writes().map { "${it.method} ${it.path}" },
            )
            assertEquals(1, deleted)
            holder.state.first { s -> s.weeks.isNotEmpty() && s.entries().none { it.workout?.id == 81L } }
        }

    @Test
    fun `SPEC-5 a folder workout left behind is listed on the page, and Retry removes it`() =
        runTest {
            calendar.refuseWorkoutRemoval = true
            val holder = loaded()
            holder.checked(81)

            holder.confirmDelete()!!.join()

            assertTrue(
                holder.state.value.delete
                    ?.outcome
                    .orEmpty()
                    .startsWith(WorkoutDeleteService.NOT_FROM_FOLDER),
            )
            val record =
                calendar.store
                    .load()
                    .plans
                    .getValue("$PLAN")
            assertEquals(DeletionState.EVENT_REMOVED, record.deletedWorkouts.getValue(81).state)
            holder.refresh().join()
            assertEquals(
                listOf(81L),
                holder.state.value.unfinishedDeletes
                    .map { it.workoutId },
            )

            calendar.refuseWorkoutRemoval = false
            holder.retryDelete(81)!!.join()
            holder.refresh().join()

            assertNull(holder.state.value.retryError)
            assertEquals(emptyList(), holder.state.value.unfinishedDeletes)
            assertEquals(
                DeletionState.COMPLETE,
                calendar.store
                    .load()
                    .plans
                    .getValue("$PLAN")
                    .deletedWorkouts
                    .getValue(81)
                    .state,
            )
        }

    @Test
    fun `RR-3 a leftover workout whose date has passed says to remove it in intervals icu, and its Retry is off`() =
        runTest {
            // Workout 80, of Tue 2 Mar, was deleted from the calendar and its folder workout left behind.
            calendar.events.remove(calendar.event(80))
            calendar.storeRecord(
                calendar.record().copy(
                    deletedWorkouts =
                        mapOf(80L to DeletedWorkoutRecord("${calendar.date(1)}", OWNER, EVENT_OFFSET + 80, DeletionState.EVENT_REMOVED)),
                ),
            )
            val holder = loaded()

            val past =
                holder.state
                    .first { s -> s.unfinishedDeletes.any { it.workoutId == 80L } }
                    .unfinishedDeletes
                    .single { it.workoutId == 80L }
            assertTrue(past.past)
            assertEquals("Easy 3 mi, Tue 2 Mar, is still in the plan folder. ${WorkoutDeleteService.LEFTOVER_PAST}", unfinishedLine(past))

            // Retry, called all the same, is refused and sends nothing.
            holder.retryDelete(80)!!.join()
            assertNull(holder.state.value.retryError)
            assertTrue(
                holder.state.value.unfinishedDeletes
                    .single { it.workoutId == 80L }
                    .past,
            )
            assertTrue(calendar.server.writes().isEmpty(), "${calendar.server.writes()}")
        }

    @Test
    fun `RR-3 Retry refused for a date that has passed turns Retry off for that entry, though its stored date was later`() =
        runTest {
            calendar.events.remove(calendar.event(80))
            calendar.storeRecord(
                calendar.record().copy(
                    deletedWorkouts =
                        mapOf(80L to DeletedWorkoutRecord("${calendar.date(9)}", OWNER, EVENT_OFFSET + 80, DeletionState.EVENT_REMOVED)),
                ),
            )
            val holder = loaded()
            // The unfinished deletes are settled in the background after the load, so wait for them.
            val listed = holder.state.first { s -> s.unfinishedDeletes.any { it.workoutId == 80L } }
            assertFalse(listed.unfinishedDeletes.single { it.workoutId == 80L }.past)

            holder.retryDelete(80)!!.join()
            holder.refresh().join()

            holder.state.first { s -> s.unfinishedDeletes.singleOrNull { it.workoutId == 80L }?.past == true }
            assertNull(holder.state.value.retryError)
            assertTrue(calendar.server.writes().isEmpty(), "${calendar.server.writes()}")
        }

    @Test
    fun `COR-1 a deletion whose outcome no read tells keeps the workout on the grid, listed to check again until a check finds out`() =
        runTest {
            calendar.refuseEventRemoval = true
            calendar.offlineOnEventRemoval = true
            val holder = loaded()
            holder.checked(81)

            holder.confirmDelete()!!.join()

            assertTrue(
                holder.state.value.delete
                    ?.error
                    .orEmpty()
                    .startsWith(WorkoutDeleteService.NOT_KNOWN),
            )
            holder.refresh().join()
            assertEquals(
                listOf(UnfinishedDelete(81, "Easy 4 mi", calendar.date(3).toKotlinLocalDate(), pending = true)),
                holder.state.value.unfinishedDeletes,
            )
            // Still offline, Check again cannot tell either.
            holder.checkDeletes()!!.join()
            assertEquals(CalendarHolder.STILL_NOT_KNOWN, holder.state.value.retryError)

            // Back online the workout is still on the grid, as its event is.
            calendar.failEventReads = false
            holder.refresh().join()
            assertTrue(holder.entries().any { it.workout?.id == 81L }, "${holder.entries()}")
            holder.checkDeletes()!!.join()
            holder.refresh().join()

            assertNull(holder.state.value.retryError)
            assertEquals(emptyList(), holder.state.value.unfinishedDeletes)
            assertEquals(
                emptyMap(),
                calendar.store
                    .load()
                    .plans
                    .getValue("$PLAN")
                    .deletedWorkouts,
            )
            assertTrue(holder.entries().any { it.workout?.id == 81L })
            assertEquals(
                listOf("DELETE /athlete/$OWNER/events/${EVENT_OFFSET + 81}"),
                calendar.server.writes().map { "${it.method} ${it.path}" },
            )
        }

    @Test
    fun `COR-4 while a deletion is sent the plan picker changes nothing and says so, and frees again on its outcome`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            calendar.eventRemovalGate = gate
            val holder = loaded()
            holder.checked(81)

            val confirm = holder.confirmDelete()!!
            calendar.eventRemovalReached.await()
            assertEquals(CalendarHolder.DELETING, holder.state.value.lockHint)
            holder.selectFolder(OTHER).join()
            assertEquals(PLAN, holder.state.value.selectedFolderId)
            assertTrue(holder.state.value.deleting)

            gate.complete(Unit)
            confirm.join()

            assertEquals(
                WORKOUT_DELETED,
                holder.state.value.delete
                    ?.outcome,
            )
            assertNull(holder.state.value.lockHint)
            holder.selectFolder(OTHER).join()
            assertEquals(OTHER, holder.state.value.selectedFolderId)
        }

    @Test
    fun `COR-5 a retry's error shows only while the athlete and the plan it ran for are still selected`() =
        runTest {
            calendar.refuseWorkoutRemoval = true
            session = calendar.session(COACHED)
            val holder = testCalendarHolder(session, backgroundScope)
            holder.refresh().join()
            holder.checked(81)
            holder.confirmDelete()!!.join()
            holder.refresh().join()
            assertEquals(
                listOf(81L),
                holder.state.value.unfinishedDeletes
                    .map { it.workoutId },
            )

            // Another plan chosen while the retry runs.
            val gate = CompletableDeferred<Unit>()
            calendar.workoutRemovalGate = gate
            val retry = holder.retryDelete(81)!!
            calendar.workoutRemovalReached.await()
            holder.selectFolder(OTHER).join()
            gate.complete(Unit)
            retry.join()
            assertNull(holder.state.value.retryError)

            // Back on the plan, it shows.
            holder.selectFolder(PLAN).join()
            calendar.workoutRemovalGate = null
            holder.retryDelete(81)!!.join()
            assertTrue(
                holder.state.value.retryError
                    .orEmpty()
                    .startsWith(WorkoutDeleteService.NOT_FROM_FOLDER),
            )

            // Another athlete selected before it finishes.
            val second = holder.retryDelete(81)!!
            session.select(COACHED)
            second.join()
            assertNull(holder.state.value.retryError)
        }

    /** Workout [id]'s deletion of its event, recorded as [state], on its date. */
    private fun recorded(
        id: Long,
        day: Int,
        state: String = DeletionState.EVENT_REMOVED,
    ) = id to DeletedWorkoutRecord("${calendar.date(day)}", OWNER, EVENT_OFFSET + id, state)

    @Test
    fun `AC 111 the folder view of a plan not applied leaves out a recorded deleted workout its folder still holds`() =
        runTest {
            // Fri 5 Mar's workout: its event gone, the folder's removal failed.
            calendar.events.remove(calendar.event(82))
            calendar.storeRecord(calendar.record().copy(deletedWorkouts = mapOf(recorded(82, 4))))
            calendar.applied = OTHER
            val holder = loaded()

            holder.selectFolder(PLAN).join()
            holder.state.first { !it.loading }

            val shown = holder.entries().mapNotNull { it.workout?.id }
            assertTrue(holder.entries().filter { it.workout != null }.all { it.notApplied }, "${holder.entries()}")
            assertTrue(82L !in shown, "$shown")
            assertTrue(listOf(81L, 83L, 84L).all { it in shown }, "$shown")
        }

    @Test
    fun `AC 111 and 118 a deleted workout whose date has passed counts in no week's planned or missed totals, calendar or Dashboard`() =
        runTest {
            // Mon 1 Mar's workout, never run and deleted: its event gone, the folder still holding it.
            calendar.workouts += MoveCalendar.Workout(86, PLAN, 0, "Easy 3 mi", "- 3mi easy")
            calendar.storeRecord(calendar.record().copy(deletedWorkouts = mapOf(recorded(86, 0))))
            calendar.server.on(HttpMethod.Get, "/athlete/$OWNER/wellness") { respondJson("[]") }
            val holder = loaded()

            // The settling as it loads may start the grid's read again.
            val week =
                holder.state
                    .first { s -> !s.loading && s.weeks.isNotEmpty() }
                    .weeks
                    .single { it.monday == calendar.date(0).toKotlinLocalDate() }
            assertEquals(0, week.missed)
            assertTrue(week.days.flatMap { it.entries }.none { it.workout?.id == 86L })
            assertTrue(holder.entries().none { it.workout?.id == 86L })

            val dashboard = DashboardHolder(session, backgroundScope)
            dashboard.refresh().join()
            val plan = assertNotNull(dashboard.state.value.plan, "${dashboard.state.value}")
            assertTrue(plan.thisWeek.none { it.workout?.id == 86L }, "${plan.thisWeek}")
            assertEquals(0, dashboard.state.value.weekProgress.missed)
            assertEquals(plan.thisWeek.count { it.state.planned }, dashboard.state.value.weekProgress.planned)
        }

    @Test
    fun `AC 79 a planned workout dated before today and an unplanned run offer no Delete workout`() =
        runTest {
            // Mon 1 Mar's workout, planned and not run; and today's run, paired with no event.
            calendar.workouts += MoveCalendar.Workout(86, PLAN, 0, "Easy 3 mi", "- 3mi easy")
            calendar.events +=
                MoveCalendar.Event(EVENT_OFFSET + 86, "WORKOUT", "${calendar.date(0)}T00:00:00", "Easy 3 mi", "- 3mi easy", PLAN, 86)
            calendar.runToday = true
            val holder = loaded()

            val past = holder.entryOf(86)
            val unplanned = holder.entries().single { it.workout == null && it.activity?.id == "r2" }
            for (entry in listOf(past, unplanned)) {
                assertTrue(!holder.deletable(entry), entry.title)
                holder.select(entry)
                assertNull(holder.state.value.delete, entry.title)
            }
            assertTrue(calendar.server.writes().isEmpty())
        }
}
