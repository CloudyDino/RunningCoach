package com.runningcoach.ui

import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.Zone
import com.runningcoach.ui.components.ChipLook
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EntriesTest {
    private val date = LocalDate.of(2027, 3, 1)
    private val run =
        RunActivity("a1", date.atTime(7, 0), "Run", 8046.72, 2700, 2760, false, 501, name = "Morning run", averageHeartrate = 148.4)

    private fun entry(
        state: EntryState,
        distanceM: Double? = null,
        timeSec: Double? = null,
        activity: RunActivity? = null,
        zone: Zone? = null,
    ) = DayEntry(
        date,
        "Easy",
        state,
        zone,
        false,
        distanceM,
        timeSec,
        CalendarEvent(501, CalendarEvent.WORKOUT, date, "", null, null),
        null,
        activity,
    )

    @Test
    fun `a chip shows the run once done, else the planned distance or time, and says missed under a missed title`() {
        assertEquals("5.0 mi", entry(EntryState.COMPLETED, distanceM = 9000.0, activity = run).chipMeta(Units.MILES))
        assertEquals("8.0 km", entry(EntryState.PLANNED, distanceM = 8000.0).chipMeta(Units.KILOMETRES))
        assertEquals("30 min", entry(EntryState.PLANNED, timeSec = 1799.0).chipMeta(Units.MILES))
        assertEquals("missed", entry(EntryState.MISSED, distanceM = 8000.0).chipMeta(Units.KILOMETRES))
        assertEquals("8.0 km", entry(EntryState.MISSED, distanceM = 8000.0).chipMeta(Units.KILOMETRES, singleLine = true))
        assertNull(entry(EntryState.NOTE).chipMeta(Units.MILES))
    }

    @Test
    fun `chip looks and kind labels follow the entry state`() {
        assertEquals(ChipLook.DONE, entry(EntryState.UNPLANNED).look)
        assertEquals(ChipLook.MISSED, entry(EntryState.MISSED).look)
        assertEquals(ChipLook.PLANNED, entry(EntryState.NOTE).look)
        assertEquals("Threshold", entry(EntryState.PLANNED, zone = Zone.T).kindLabel)
        assertEquals("Run", entry(EntryState.UNPLANNED).kindLabel)
        assertEquals("Note", entry(EntryState.NOTE).kindLabel)
    }

    @Test
    fun `a run's cells use the display unit and a dash for missing figures`() {
        val cells = runCells(run, Units.MILES)
        assertEquals(RunCells("1 Mar", "Morning run", "5.0 mi", "45:00", "9:00", "148 bpm"), cells)
        val bare = runCells(RunActivity("a2", date.atTime(7, 0), "TrailRun", null, null, null, false, null), Units.KILOMETRES)
        assertEquals(RunCells("1 Mar", "TrailRun", "–", "–", "–", "–"), bare)
    }

    @Test
    fun `the detail table lists planned against done only for figures either side has`() {
        val rows = plannedAgainstDone(entry(EntryState.COMPLETED, distanceM = 8000.0, activity = run), Units.MILES)

        assertEquals(
            listOf(
                listOf("Distance", "5.0 mi", "5.0 mi"),
                listOf("Time", "–", "45:00"),
                listOf("Pace", "", "9:00 /mi"),
                listOf("Avg HR", "", "148 bpm"),
            ),
            rows,
        )
        assertEquals(emptyList(), plannedAgainstDone(entry(EntryState.NOTE), Units.MILES))
    }

    @Test
    fun `zone and method labels have one spelling`() {
        assertEquals("Easy (E)", Zone.E.nameWithCode)
        assertEquals("Sub-threshold", Zone.SUB_T.nameWithCode)
        assertEquals("Norwegian Singles", MethodId.SINGLES.displayName)
        assertEquals("4:38–4:58 /km", Units.KILOMETRES.paceRange(447.0, 480.0))
        assertEquals("7:30 /mi", Units.MILES.paceRange(450.0, 450.2))
    }
}
