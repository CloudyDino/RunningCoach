package com.runningcoach.ui

import com.runningcoach.app.AcceptService
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.RevisionService
import com.runningcoach.app.ThresholdWriter
import com.runningcoach.app.VerificationRunner
import com.runningcoach.data.DeletedWorkoutRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.ui.MoveCalendar.Companion.EVENT_OFFSET
import com.runningcoach.ui.MoveCalendar.Companion.OWNER
import com.runningcoach.ui.MoveCalendar.Companion.PLAN
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The calendar as the App wires it ([calendarHolder]) to a real [SuggestionsHolder] (availability SPEC AC 105, COR-6), on
 * [MoveCalendar]: a confirmed delete, and a settling that changes a deletion, each mark the analysis out of date.
 */
class CalendarSuggestionsWiringTest {
    @TempDir
    lateinit var dir: Path

    private val calendar by lazy { MoveCalendar(dir) }

    private fun suggestions(
        session: AthleteSession,
        scope: CoroutineScope,
    ): SuggestionsHolder {
        val writer = PlanWriter(session, VerificationRunner(session))
        return SuggestionsHolder(
            session,
            AnalysisService(session),
            AcceptService(session, VerificationRunner(session)),
            scope,
            ThresholdWriter(session),
            RevisionService(session, writer),
        )
    }

    @Test
    fun `availability AC 105 a delete confirmed on the App's calendar marks the Suggestions analysis out of date`() =
        runTest {
            val session = calendar.session()
            val suggestions = suggestions(session, backgroundScope)
            val holder = calendarHolder(session, backgroundScope, suggestions)
            holder.refresh().join()
            assertFalse(suggestions.state.value.stale)
            holder.select(
                holder.state.value.weeks
                    .flatMap { w -> w.days.flatMap { it.entries } }
                    .single { it.workout?.id == 81L },
            )
            holder.state.first { it.delete?.status == MoveEntryStatus.Enabled }
            holder.openDeleteCheck()!!.join()

            holder.confirmDelete()!!.join()

            assertEquals(
                WORKOUT_DELETED,
                holder.state.value.delete
                    ?.outcome,
            )
            assertTrue(suggestions.state.value.stale)
        }

    @Test
    fun `COR-2 a span saved on the App's calendar reloads the plan builder and marks the Suggestions analysis out of date`() =
        runTest {
            val session = calendar.session()
            val suggestions = suggestions(session, backgroundScope)
            var builderReloads = 0
            val holder = calendarHolder(session, backgroundScope, suggestions) { builderReloads++ }
            holder.refresh().join()
            assertFalse(suggestions.state.value.stale)

            holder.clickDay(LocalDate.of(2027, 3, 20).toKotlinLocalDate())
            holder.spans.save()!!.join()

            assertEquals(SPAN_SAVED, holder.state.value.spanReceipt)
            assertEquals(1, builderReloads)
            assertTrue(suggestions.state.value.stale)
        }

    @Test
    fun `COR-6 a settling as the calendar loads that changes a deletion marks the Suggestions analysis out of date`() =
        runTest {
            // Workout 81's deletion was pending when the app stopped; its event is gone.
            calendar.events.remove(calendar.event(81))
            calendar.storeRecord(
                calendar.record().copy(
                    deletedWorkouts =
                        mapOf(81L to DeletedWorkoutRecord("${calendar.date(3)}", OWNER, EVENT_OFFSET + 81, DeletionState.PENDING)),
                ),
            )
            val session = calendar.session()
            val suggestions = suggestions(session, backgroundScope)

            calendarHolder(session, backgroundScope, suggestions)

            suggestions.state.first { it.stale }
            assertEquals(
                DeletionState.EVENT_REMOVED,
                calendar.store
                    .load()
                    .plans
                    .getValue("$PLAN")
                    .deletedWorkouts
                    .getValue(81)
                    .state,
            )
            assertTrue(calendar.server.writes().isEmpty(), "${calendar.server.writes()}")
        }
}
