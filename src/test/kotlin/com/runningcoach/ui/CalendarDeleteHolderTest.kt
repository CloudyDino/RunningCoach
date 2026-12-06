package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.WorkoutDeleteService
import com.runningcoach.data.DeletionState
import com.runningcoach.domain.MoveCheck
import com.runningcoach.ui.MoveCalendar.Companion.EVENT_OFFSET
import com.runningcoach.ui.MoveCalendar.Companion.NOTE_ID
import com.runningcoach.ui.MoveCalendar.Companion.OTHER
import com.runningcoach.ui.MoveCalendar.Companion.OTHER_EVENT_ID
import com.runningcoach.ui.MoveCalendar.Companion.OWNER
import com.runningcoach.ui.MoveCalendar.Companion.PLAN
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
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
        val holder = CalendarHolder(session, backgroundScope, onDeleted = { deleted++ })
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
            assertEquals(calendar.date(3), preview.date)
            assertEquals(calendar.date(0), preview.check.weekVolume?.monday)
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
}
