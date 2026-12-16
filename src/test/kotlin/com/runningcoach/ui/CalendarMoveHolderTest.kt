package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.MoveService
import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.MovedEventRecord
import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.MoveChange
import com.runningcoach.domain.MoveCheck
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.ui.MoveCalendar.Companion.COACHED
import com.runningcoach.ui.MoveCalendar.Companion.EVENT_OFFSET
import com.runningcoach.ui.MoveCalendar.Companion.NOTE_ID
import com.runningcoach.ui.MoveCalendar.Companion.OTHER
import com.runningcoach.ui.MoveCalendar.Companion.OTHER_EVENT_ID
import com.runningcoach.ui.MoveCalendar.Companion.OWNER
import com.runningcoach.ui.MoveCalendar.Companion.TODAY
import com.runningcoach.ui.components.DateCommit
import com.runningcoach.ui.components.UNAVAILABLE_DATE_MESSAGE
import com.runningcoach.ui.components.commitDateInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The calendar holder's move of a workout (move SPEC AC 1–29, 65–74, 114–117) on [MoveCalendar]: the drawer's entry,
 * picker, drag and drop, preview, accepted deviation, Cancel and Esc, and Save, every write through [MoveService].
 */
class CalendarMoveHolderTest {
    @TempDir
    lateinit var dir: Path

    private val calendar by lazy { MoveCalendar(dir) }

    private fun mar(day: Int) = LocalDate.of(2027, 3, day)

    private lateinit var session: AthleteSession

    /** How many times the holder said a save may have written. */
    private var moved = 0

    private suspend fun TestScope.loaded(vararg coached: String): CalendarHolder {
        session = calendar.session(*coached)
        val holder = testCalendarHolder(session, backgroundScope, onMoved = { moved++ })
        holder.refresh().join()
        return holder
    }

    private fun CalendarHolder.entries() = state.value.weeks.flatMap { w -> w.days.flatMap { it.entries } }

    private fun CalendarHolder.entryOf(workoutId: Long) = entries().single { it.workout?.id == workoutId }

    /** Opens [workoutId]'s drawer and waits until "Move to…" is checked. */
    private suspend fun CalendarHolder.opened(workoutId: Long): MoveState {
        select(entryOf(workoutId))
        return state.first { it.move?.workoutId == workoutId && it.move?.status != null }.move!!
    }

    private val move: CalendarHolder.() -> MoveState get() = { assertNotNull(state.value.move) }

    private fun awayOn(
        date: LocalDate,
        note: String = "Trip",
    ) = calendar.store.updateAthlete(OWNER) { it.copy(awayPeriods = listOf(AwayPeriodRecord("$date", "$date", note = note))) }

    @Test
    fun `AC 1, 2, 3 and 5 only a planned workout of the plan, today or later, offers Move to`() =
        runTest {
            val holder = loaded()

            assertEquals(MoveEntryStatus.Enabled, holder.opened(81).status)
            // A done workout, a note, another plan's workout, and a workout dated before today.
            val done = holder.entryOf(80)
            assertEquals(EntryState.COMPLETED, done.state)
            for (entry in listOf(
                done,
                holder.entries().single { it.event?.id == NOTE_ID },
                holder.entries().single {
                    it.event?.id ==
                        OTHER_EVENT_ID
                },
            )) {
                holder.select(entry)
                assertNull(holder.state.value.move, entry.title)
            }
            assertFalse(holder.movable(holder.entryOf(81).copy(date = mar(2).toKotlinLocalDate())))
            assertTrue(calendar.server.writes().isEmpty())
        }

    @Test
    fun `move AC 132 a chip whose event lost its plan link finds its workout through the record's map, and moves`() =
        runTest {
            val i = calendar.events.indexOfFirst { it.workoutId == 81L }
            calendar.events[i] =
                calendar.events[i].let { MoveCalendar.Event(it.id, it.category, it.start, it.name, it.description, null, null) }
            assertTrue(loaded().entries().none { it.workout?.id == 81L })

            // Mapped on another athlete's calendar, it is not this one's.
            val event = EVENT_OFFSET + 81
            calendar.storeRecord(calendar.record().copy(movedEvents = mapOf(event to MovedEventRecord(81, COACHED))))
            assertTrue(loaded().entries().none { it.workout?.id == 81L })
            calendar.storeRecord(calendar.record().copy(movedEvents = mapOf(event to MovedEventRecord(81, OWNER))))
            val holder = loaded()

            assertEquals(event, holder.entryOf(81).event?.id)
            assertTrue(holder.movable(holder.entryOf(81)))
            assertEquals(MoveEntryStatus.Enabled, holder.opened(81).status)
        }

    @Test
    fun `AC 8, 9 and 10 Move to is disabled without a record, for today's workout after today's run, and without a time zone`() =
        runTest {
            calendar.runToday = true
            assertEquals(MoveEntryStatus.Disabled(MoveCheck.RAN_TODAY), loaded().opened(85).status)
            calendar.runToday = false
            calendar.storeRecord(null)
            assertEquals(MoveEntryStatus.Disabled(MoveService.NO_RECORD), loaded().opened(81).status)
            calendar.storeRecord()
            calendar.timezone = null
            assertEquals(MoveEntryStatus.Disabled(MoveCheck.NO_TIME_ZONE), loaded().opened(81).status)
        }

    @Test
    fun `AC 11 and 12 an unapplied plan shows its workouts as Not applied chips and no plan's workout events, and they move`() =
        runTest {
            calendar.store.update { it.copy(plans = it.plans + ("$OTHER" to calendar.record().copy(folderId = OTHER))) }
            val holder = loaded()

            holder.selectFolder(OTHER).join()

            val entries = holder.entries()
            val notApplied = entries.filter { it.notApplied }
            assertEquals(
                listOf(91L to mar(3).toKotlinLocalDate(), 92L to mar(10).toKotlinLocalDate()),
                notApplied.map {
                    it.workout?.id to
                        it.date
                },
            )
            assertTrue(notApplied.all { it.state == EntryState.PLANNED && it.event == null })
            // Neither the applied plan's nor an old plan's workout events; the note, and the done run.
            assertTrue(entries.none { it.event?.category == "WORKOUT" }, "$entries")
            assertTrue(entries.any { it.event?.id == NOTE_ID })
            // The run done for the applied plan's left-out workout is still done, and from that plan.
            val done = entries.single { it.activity?.id == "r1" }
            assertEquals(EntryState.COMPLETED, done.state)
            assertTrue(done.fromAppliedPlan)
            assertEquals(MoveEntryStatus.Enabled, holder.opened(92).status)
        }

    @Test
    fun `move C COR-6 with an unapplied plan shown, the applied plan's events whose link a move dropped are left out as its own`() =
        runTest {
            // Workouts 80 (done as run r1) and 81 lost their events' plan links in a move; the applied plan's record maps them.
            for (id in listOf(80L, 81L)) {
                val i = calendar.events.indexOfFirst { it.workoutId == id }
                calendar.events[i] =
                    calendar.events[i].let { MoveCalendar.Event(it.id, it.category, it.start, it.name, it.description, null, null) }
            }
            val moved = listOf(80L, 81L).associate { EVENT_OFFSET + it to MovedEventRecord(it, OWNER) }
            calendar.store.update {
                it.copy(
                    plans =
                        mapOf(
                            "${MoveCalendar.PLAN}" to calendar.record().copy(movedEvents = moved),
                            "$OTHER" to calendar.record().copy(folderId = OTHER),
                        ),
                )
            }
            val holder = loaded()

            holder.selectFolder(OTHER).join()

            val entries = holder.entries()
            assertTrue(entries.none { it.event?.category == "WORKOUT" }, "$entries")
            val done = entries.single { it.activity?.id == "r1" }
            assertEquals(EntryState.COMPLETED, done.state)
            assertTrue(done.fromAppliedPlan)
        }

    @Test
    fun `AC 13 to 17 the picker offers today to the plan's end, its own date closes it, and a date previews a move or a swap`() =
        runTest {
            val holder = loaded()
            holder.opened(81)

            holder.openMovePicker()

            val picking = holder.move()
            assertTrue(picking.picking)
            assertEquals(
                listOf(false, true, true, false),
                listOf(mar(2), TODAY, mar(9), mar(10)).map { picking.selectable(it.toKotlinLocalDate()) },
            )
            // A typed date the picker does not offer is a field error, never a preview.
            assertEquals(DateCommit.Error(UNAVAILABLE_DATE_MESSAGE), commitDateInput("2027-03-10", null, picking::selectable))
            val requests = calendar.server.requests.size
            assertNull(holder.chooseMoveDate(mar(4).toKotlinLocalDate()))
            assertFalse(holder.move().picking)
            assertNull(holder.move().preview)
            assertEquals(requests, calendar.server.requests.size)

            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            assertEquals(
                listOf(81L to mar(6)),
                holder
                    .move()
                    .preview!!
                    .check.changes
                    .map { it.workoutId to it.to.toJavaLocalDate() },
            )
            holder.chooseMoveDate(mar(5).toKotlinLocalDate())!!.join()
            assertEquals(
                listOf(81L, 82L),
                holder
                    .move()
                    .preview!!
                    .check.changes
                    .map { it.workoutId },
            )
            assertTrue(calendar.server.writes().isEmpty())
        }

    @Test
    fun `AC 18 to 21 a drop previews as the picker does, its own day or outside the grid nothing, and an unoffered day its block`() =
        runTest {
            val holder = loaded()
            holder.opened(81)
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            val picked = holder.move().preview
            holder.cancelMove()

            holder.drop(holder.entryOf(81), mar(6).toKotlinLocalDate())!!.join()

            assertEquals(picked, holder.move().preview)
            holder.cancelMove()
            assertNull(holder.drop(holder.entryOf(81), mar(4).toKotlinLocalDate()))
            assertNull(holder.drop(holder.entryOf(81), null))
            assertNull(holder.move().preview)
            // A done workout, or the race, cannot be dragged.
            assertFalse(holder.draggable(holder.entryOf(80)))
            assertFalse(holder.draggable(holder.entryOf(81).copy(race = true)))
            assertNull(holder.drop(holder.entryOf(80), mar(6).toKotlinLocalDate()))

            holder.drop(holder.entryOf(81), mar(2).toKotlinLocalDate())!!.join()
            assertEquals(
                listOf(MoveCheck.PAST),
                holder
                    .move()
                    .preview!!
                    .check.hardBlocks,
            )
            assertFalse(holder.move().canSave)
        }

    @Test
    fun `AC 25 to 29 and 65 to 68 Save needs no hard block, and an accepted deviation with a reason for a violation`() =
        runTest {
            awayOn(mar(6))
            val holder = loaded()
            holder.opened(81)
            holder.chooseMoveDate(mar(8).toKotlinLocalDate())!!.join()
            assertEquals(
                emptyList(),
                holder
                    .move()
                    .preview!!
                    .check.violations,
            )
            assertTrue(holder.move().canSave)

            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            assertEquals(
                listOf("Unavailable day"),
                holder
                    .move()
                    .preview!!
                    .check.violations
                    .map { it.label },
            )
            assertFalse(holder.move().canSave)
            holder.setDeviationAccepted(true)
            holder.setDeviationReason("   ")
            assertFalse(holder.move().canSave)
            // An edit that would take the reason past 200 characters, as a paste at its start does, is not taken.
            val typed = "y".repeat(195)
            holder.setDeviationReason(typed)
            holder.setDeviationReason("pasted in" + typed)
            assertEquals(typed, holder.move().reason)
            assertTrue(holder.move().reasonTooLong)
            holder.setDeviationReason("x".repeat(250))
            assertEquals(typed, holder.move().reason)
            holder.setDeviationReason("x".repeat(PlanDeviations.MAX_REASON_LENGTH))
            assertFalse(holder.move().reasonTooLong)
            assertEquals(PlanDeviations.MAX_REASON_LENGTH, holder.move().reason.length)
            assertTrue(holder.move().canSave)
            holder.setDeviationAccepted(false)
            assertFalse(holder.move().canSave)
            assertEquals(PlanDeviations.MAX_REASON_LENGTH, holder.move().reason.length)

            holder.setDeviationAccepted(true)
            holder.chooseMoveDate(mar(8).toKotlinLocalDate())!!.join()
            assertFalse(holder.move().accepted)
            assertEquals("", holder.move().reason)
        }

    @Test
    fun `AC 69 to 71 Cancel and the first Esc clear the preview, Esc closes the picker, and the next Esc the drawer`() =
        runTest {
            val holder = loaded()
            holder.opened(81)
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            val requests = calendar.server.requests.size

            holder.cancelMove()
            assertEquals(requests, calendar.server.requests.size)
            assertNull(holder.move().preview)
            assertNotNull(holder.state.value.selection)
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            holder.escape()
            assertNull(holder.move().preview)
            assertNotNull(holder.state.value.selection)
            holder.openMovePicker()
            holder.escape()
            assertFalse(holder.move().picking)
            assertNull(holder.move().preview)
            assertNotNull(holder.state.value.selection)
            holder.escape()

            assertNull(holder.state.value.selection)
            assertTrue(calendar.server.writes().isEmpty())
        }

    @Test
    fun `AC 72 while a save runs Save is disabled, and Cancel, Esc and the deviation change neither the preview nor the save`() =
        runTest {
            val holder = loaded()
            holder.opened(81)
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            val gate = CompletableDeferred<Unit>()
            calendar.putGate = gate

            val save = holder.saveMove()!!
            calendar.putReached.await()
            val saving = holder.move()
            assertTrue(saving.saving)
            assertFalse(saving.canSave)
            holder.cancelMove()
            holder.escape()
            holder.setDeviationAccepted(true)
            holder.clearSelection()
            assertEquals(saving, holder.move())
            assertNull(holder.saveMove())

            gate.complete(Unit)
            save.join()
            assertTrue(holder.move().verified, "${holder.move().report}")
            assertNull(holder.move().preview)
        }

    @Test
    fun `AC 73 another athlete selected closes the picker and the preview, sending nothing`() =
        runTest {
            val holder = loaded(COACHED)
            holder.opened(81)
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()

            assertNotNull(holder.move().preview)

            session.select(COACHED)

            assertNull(holder.state.first { it.move == null }.move)
            assertTrue(calendar.server.writes().isEmpty())
        }

    @Test
    fun `SEC-1 another athlete selected while a save's first PUT is held sends no further move write and restores the first`() =
        runTest {
            val holder = loaded(COACHED)
            holder.opened(81)
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            val gate = CompletableDeferred<Unit>()
            calendar.putGate = gate
            val save = holder.saveMove()!!
            calendar.putReached.await()

            session.select(COACHED)
            holder.state.first { it.move == null }
            gate.complete(Unit)
            save.join()

            // The held workout PUT landed after the switch; only its restoring PUT follows it, and no event is written.
            val writes = calendar.server.writes()
            assertEquals(listOf("/athlete/$OWNER/workouts/81", "/athlete/$OWNER/workouts/81"), writes.map { it.path })
            assertTrue(""""day":5""" in writes.first().body, writes.first().body)
            assertTrue(""""day":3""" in writes.last().body, writes.last().body)
            assertEquals(3, calendar.workouts.single { it.id == 81L }.day)
            assertEquals("2027-03-04T00:00:00", calendar.event(81).start)
            assertEquals(
                calendar.record(),
                calendar.store
                    .load()
                    .plans
                    .getValue("8"),
            )
            // The late result is not shown under the athlete now selected.
            assertNull(holder.state.value.move)
        }

    @Test
    fun `SEC-1 an athlete switched away and back while a save's first PUT is held still stops the save and restores it`() =
        runTest {
            val holder = loaded(COACHED)
            holder.opened(81)
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            val gate = CompletableDeferred<Unit>()
            calendar.putGate = gate
            val save = holder.saveMove()!!
            calendar.putReached.await()

            session.select(COACHED)
            holder.state.first { it.move == null }
            session.select(OWNER)
            gate.complete(Unit)
            save.join()

            // The owner is selected again, but the switch in between stops the save: the held PUT is restored, no event written.
            val writes = calendar.server.writes()
            assertEquals(listOf("/athlete/$OWNER/workouts/81", "/athlete/$OWNER/workouts/81"), writes.map { it.path })
            assertTrue(""""day":3""" in writes.last().body, writes.last().body)
            assertEquals(3, calendar.workouts.single { it.id == 81L }.day)
            assertEquals("2027-03-04T00:00:00", calendar.event(81).start)
            assertEquals(
                calendar.record(),
                calendar.store
                    .load()
                    .plans
                    .getValue("8"),
            )
        }

    @Test
    fun `AC 73 another plan chosen closes the picker and the preview, and leaves nothing to save`() =
        runTest {
            calendar.store.update { it.copy(plans = it.plans + ("$OTHER" to calendar.record().copy(folderId = OTHER))) }
            val holder = loaded()
            holder.opened(81)
            holder.openMovePicker()
            assertTrue(holder.move().picking)

            holder.selectFolder(OTHER).join()

            assertNull(holder.state.value.move)
            holder.selectFolder(MoveCalendar.PLAN).join()
            holder.opened(81)
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            assertTrue(holder.move().canSave)

            holder.selectFolder(OTHER).join()

            assertNull(holder.state.value.move)
            assertNull(holder.saveMove())
            holder.escape()
            assertTrue(calendar.server.writes().isEmpty())
        }

    @Test
    fun `move-B RR-2 while a save runs another plan chosen changes nothing, and the save's outcome shows on its own plan`() =
        runTest {
            calendar.store.update { it.copy(plans = it.plans + ("$OTHER" to calendar.record().copy(folderId = OTHER))) }
            val holder = loaded()
            holder.opened(81)
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            val gate = CompletableDeferred<Unit>()
            calendar.putGate = gate
            val save = holder.saveMove()!!
            calendar.putReached.await()
            assertTrue(holder.state.value.savingMove)

            holder.selectFolder(OTHER).join()

            assertEquals(MoveCalendar.PLAN, holder.state.value.selectedFolderId)
            assertTrue(holder.move().saving)
            gate.complete(Unit)
            save.join()
            assertTrue(holder.move().verified, "${holder.move().report}")
            assertFalse(holder.state.value.savingMove)
            // Once it is done, another plan may be chosen again.
            holder.selectFolder(OTHER).join()
            assertEquals(OTHER, holder.state.value.selectedFolderId)
        }

    @Test
    fun `move C RR-3 a save cancelled during its event PUT restores the workout it wrote, and the controls unlock`() =
        runTest {
            val holder = loaded()
            holder.opened(81)
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            val gate = CompletableDeferred<Unit>()
            calendar.eventPutGate = gate
            val save = holder.saveMove()!!
            calendar.eventPutReached.await()
            assertTrue(holder.state.value.savingMove)

            save.cancelAndJoin()

            assertFalse(holder.state.value.savingMove)
            assertFalse(holder.move().saving)
            assertTrue(
                session.writes.inFlight.value
                    .isEmpty(),
            )
            // The workout PUT landed and the event PUT was cancelled unanswered: it reads back unmoved, so only the
            // workout is restored, and the record is left as it was.
            val writes = calendar.server.writes()
            assertEquals(
                listOf("/athlete/$OWNER/workouts/81", "/athlete/$OWNER/events/${EVENT_OFFSET + 81}", "/athlete/$OWNER/workouts/81"),
                writes.map { it.path },
            )
            assertTrue(""""day":3""" in writes.last().body, writes.last().body)
            assertEquals(3, calendar.workouts.single { it.id == 81L }.day)
            assertEquals("2027-03-04T00:00:00", calendar.event(81).start)
            assertEquals(
                calendar.record(),
                calendar.store
                    .load()
                    .plans
                    .getValue("8"),
            )
        }

    @Test
    fun `move C RR-3 an unexpected exception during a save restores what it wrote, shows an error, and the controls unlock`() =
        runTest {
            val holder = loaded()
            holder.opened(81)
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            calendar.eventPutFault = IllegalStateException("synthetic engine fault")

            holder.saveMove()!!.join()

            assertFalse(holder.state.value.savingMove)
            val move = holder.move()
            assertFalse(move.saving)
            assertTrue(move.error.orEmpty().startsWith("Saving the move failed unexpectedly"), move.error)
            assertTrue(
                session.writes.inFlight.value
                    .isEmpty(),
            )
            assertEquals(3, calendar.workouts.single { it.id == 81L }.day)
            assertEquals("2027-03-04T00:00:00", calendar.event(81).start)
            assertEquals(
                calendar.record(),
                calendar.store
                    .load()
                    .plans
                    .getValue("8"),
            )
        }

    @Test
    fun `CA-12 the docked drawer's default entry offers Move to as a chosen chip does`() =
        runTest {
            val holder = loaded()
            val shown = holder.state.value.shownSelection(docked = true)
            assertEquals(85L, (shown as CalendarSelection.Entry).entry.workout?.id)

            holder.showDefault(shown)

            val move = holder.state.first { it.move?.status != null }.move!!
            assertEquals(85L to MoveEntryStatus.Enabled, move.workoutId to move.status)
            holder.openMovePicker()
            assertTrue(holder.move().picking)
            // A chip chosen after it is the drawer's, whatever the default shows.
            holder.opened(81)
            holder.showDefault(shown)
            assertEquals(81L, holder.move().workoutId)
        }

    @Test
    fun `AC 89 and 156 a preview stale at Save is replaced by the fresh one, its acceptance cleared, with the notice`() =
        runTest {
            awayOn(mar(6))
            val holder = loaded()
            holder.opened(81)
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            holder.setDeviationAccepted(true)
            holder.setDeviationReason("Trip moved")
            awayOn(mar(6), note = "Conference")

            holder.saveMove()!!.join()

            val stale = holder.move()
            assertEquals(CalendarHolder.STALE_MOVE, stale.notice)
            assertTrue(
                "Conference" in
                    stale.preview!!
                        .check.violations
                        .single()
                        .reason,
            )
            assertFalse(stale.accepted)
            assertEquals("", stale.reason)
            assertTrue(calendar.server.writes().isEmpty())
        }

    @Test
    fun `AC 114 to 116 a saved move is verified, its chip shows on its new date, and its drawer lists the accepted deviation`() =
        runTest {
            awayOn(mar(6))
            val holder = loaded()
            holder.opened(81)
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            holder.setDeviationAccepted(true)
            holder.setDeviationReason("Work trip")

            holder.saveMove()!!.join()

            assertTrue(holder.move().verified, "${holder.move().report}")
            val moved =
                holder.state.first { s ->
                    !s.loading &&
                        s.weeks.any { w ->
                            w.days.any { d -> d.date == mar(6).toKotlinLocalDate() && d.entries.any { it.workout?.id == 81L } }
                        }
                }
            assertEquals(listOf(AcceptedDeviation(81, mar(6), "Unavailable day", null, "Work trip")), moved.deviations[81L])
            assertEquals("Deviation accepted: Unavailable day — Work trip", deviationLine(moved.deviations.getValue(81L).single()))
            assertEquals(mar(6).toKotlinLocalDate(), holder.move().date)
            assertEquals(
                listOf(AcceptedDeviationRecord(81, "2027-03-06", "Unavailable day", null, "Work trip")),
                calendar.store
                    .load()
                    .plans
                    .getValue("8")
                    .acceptedDeviations,
            )
        }

    /** What the grid shows on new dates for the holder's move now. */
    private fun CalendarHolder.shown() = shownMove(state.value.move, state.value.weeks, ::draggable)

    /** The title of workout [workoutId]'s chip on [date]. */
    private fun CalendarHolder.titleOn(
        date: LocalDate,
        workoutId: Long,
    ) = entries().single { it.date == date.toKotlinLocalDate() && it.workout?.id == workoutId }.title

    @Test
    fun `AC 22 a saved swap stays shown exchanged until the grid is read again, and the next preview forgets it`() =
        runTest {
            val holder = loaded()
            holder.opened(81)
            holder.chooseMoveDate(mar(5).toKotlinLocalDate())!!.join()
            val swap =
                holder
                    .move()
                    .preview!!
                    .check.changes
            assertEquals(2, swap.size)

            assertEquals(0, moved)
            holder.saveMove()!!.join()

            assertTrue(holder.move().verified, "${holder.move().report}")
            assertEquals(1, moved, "the analysis is told")
            assertEquals(swap, holder.move().landing)
            // COR-2: the reread after the save ends it, and the grid it built shows the swap itself.
            val reread = holder.state.first { s -> !s.loading && s.move?.landing?.isEmpty() == true }
            assertEquals(emptyList(), shownMove(reread.move, reread.weeks, holder::draggable))
            assertEquals("Easy 4 mi" to "Easy 5 mi", holder.titleOn(mar(5), 82) to holder.titleOn(mar(4), 81))
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            assertEquals(emptyList(), holder.move().landing)
        }

    @Test
    fun `COR-2 a reread failing after a saved move drops the copies and shows the error`() =
        runTest {
            val holder = loaded()
            holder.opened(81)
            holder.chooseMoveDate(mar(5).toKotlinLocalDate())!!.join()
            calendar.failFolderReadsAfterWrites = true

            holder.saveMove()!!.join()

            assertTrue(holder.move().verified, "${holder.move().report}")
            val failed = holder.state.first { s -> !s.loading && s.error != null }
            assertEquals(emptyList(), failed.move?.landing)
            assertEquals(emptyList(), shownMove(failed.move, failed.weeks, holder::draggable))
        }

    @Test
    fun `B4 a move of one session shows on its new date while checked, previewed and saving, and once saved until the reread`() =
        runTest {
            val holder = loaded()
            holder.opened(81)
            val oneMove = listOf(MoveChange(81, 81, "Easy 4 mi", mar(4).toKotlinLocalDate(), mar(6).toKotlinLocalDate()))

            val check = holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!
            assertEquals(oneMove, holder.shown(), "while the move is checked")
            check.join()
            assertEquals(oneMove, holder.shown(), "previewed")
            holder.cancelMove()
            assertEquals(emptyList(), holder.shown(), "cancelled")

            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            val gate = CompletableDeferred<Unit>()
            calendar.putGate = gate
            val save = holder.saveMove()!!
            calendar.putReached.await()
            assertEquals(oneMove, holder.shown(), "saving")
            gate.complete(Unit)
            save.join()
            assertEquals(oneMove, holder.move().landing, "saved, until the grid is read again")
            val reread = holder.state.first { s -> !s.loading && s.move?.landing?.isEmpty() == true }
            assertEquals(emptyList(), shownMove(reread.move, reread.weeks, holder::draggable))
            assertEquals(
                81L,
                reread.weeks
                    .flatMap { it.days }
                    .single { it.date == mar(6).toKotlinLocalDate() }
                    .entries
                    .single()
                    .workout
                    ?.id,
            )
        }

    @Test
    fun `B4 a failed save, another month or another athlete stops showing a move on its new date`() =
        runTest {
            calendar.rejectEventPut = true
            val holder = loaded(COACHED)
            holder.opened(81)
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            holder.saveMove()!!.join()
            assertNotNull(holder.move().error)
            assertEquals(emptyList(), holder.shown(), "failed")

            calendar.rejectEventPut = false
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            assertEquals(1, holder.shown().size)
            holder.stepMonth(1).join()
            assertEquals(emptyList(), holder.shown(), "another month")
            holder.stepMonth(-1).join()
            assertEquals(emptyList(), holder.shown(), "back on the month, until a date is chosen again")

            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            assertEquals(1, holder.shown().size)
            session.select(COACHED)
            holder.state.first { it.move == null }
            assertEquals(emptyList(), holder.shown(), "another athlete")
        }

    @Test
    fun `COR-3 a save that stopped on an exception, was cancelled, failed or failed its read-back tells the analysis`() =
        runTest {
            val holder = loaded()
            holder.opened(81)

            // Each of the first three restores what it wrote, so the next starts from the same calendar.
            calendar.eventPutFault = IllegalStateException("synthetic engine fault")
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            holder.saveMove()!!.join()
            assertTrue(
                holder
                    .move()
                    .error
                    .orEmpty()
                    .startsWith("Saving the move failed unexpectedly"),
                holder.move().error,
            )
            assertEquals(1, moved, "an exception")
            assertEquals(emptyList(), holder.shown(), "its sessions no longer show on their new dates")

            calendar.eventPutFault = null
            calendar.eventPutGate = CompletableDeferred()
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            val save = holder.saveMove()!!
            calendar.eventPutReached.await()
            save.cancelAndJoin()
            assertEquals(2, moved, "a cancelled save")

            calendar.eventPutGate = null
            calendar.rejectEventPut = true
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            holder.saveMove()!!.join()
            assertNotNull(holder.move().error)
            assertEquals(3, moved, "a failed write")

            calendar.rejectEventPut = false
            calendar.eventPutIgnored = true
            holder.chooseMoveDate(mar(6).toKotlinLocalDate())!!.join()
            holder.saveMove()!!.join()
            assertNotNull(holder.move().report)
            assertEquals(4, moved, "a failed read-back")
        }
}
