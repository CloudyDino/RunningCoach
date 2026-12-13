package com.runningcoach.ui

import com.runningcoach.app.DtoMapping
import com.runningcoach.data.ActivityDto
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.IntervalsJson
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.MoveChange
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.Zone
import com.runningcoach.testing.RepoFiles
import com.runningcoach.ui.components.ChipLook
import com.runningcoach.ui.theme.DarkExtended
import com.runningcoach.ui.theme.LightExtended
import kotlinx.datetime.LocalDate
import kotlinx.datetime.YearMonth
import kotlinx.datetime.atTime
import kotlinx.datetime.isoDayNumber
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MonthGridTest {
    private val today = LocalDate(2026, 12, 9)

    private fun leaf(
        label: String,
        distanceM: Double? = null,
        durationSec: Int? = null,
    ) = LeafStep(label, durationSec, distanceM, distanceM?.let { DistanceUnit.MI }, PaceBand(400.0, 410.0), StepIntensity.ACTIVE)

    private val easy = PlanWorkout(1, 7, 1, "Easy", null, WorkoutDoc(listOf(leaf("easy", distanceM = 8000.0))))
    private val tempo =
        PlanWorkout(
            2,
            7,
            2,
            "Tempo",
            null,
            WorkoutDoc(listOf(leaf("warm up", 3000.0), RepeatBlock(2, listOf(leaf("T", durationSec = 900))))),
        )

    private fun event(
        id: Long,
        date: LocalDate,
        workoutId: Long?,
    ) = CalendarEvent(id, CalendarEvent.WORKOUT, date, "Event $id", 7, workoutId)

    private fun run(
        id: String,
        date: LocalDate,
        paired: Long?,
        distanceM: Double = 8100.0,
    ) = RunActivity(id, date.atTime(7, 0), "Run", distanceM, 2400, 2460, false, paired)

    @ParameterizedTest
    @CsvSource(
        "2026-12, 2026-11-30, 2027-01-03, 5",
        // Monday the 1st and 28 days: exactly four rows.
        "2027-02, 2027-02-01, 2027-02-28, 4",
        // A leap February starting on a Tuesday.
        "2028-02, 2028-01-31, 2028-03-05, 5",
        // Saturday the 1st and 31 days: six rows.
        "2026-08, 2026-07-27, 2026-09-06, 6",
    )
    fun `the grid runs from the Monday on or before the 1st to the Sunday on or after the last day`(
        month: String,
        first: String,
        last: String,
        rows: Int,
    ) {
        val ym = YearMonth.parse(month)
        assertEquals(LocalDate.parse(first) to LocalDate.parse(last), MonthGrid.span(ym))
        val weeks = MonthGrid.build(ym, emptyList(), emptyList(), emptyMap(), today)
        assertEquals(rows, weeks.size)
        assertEquals(ym.days.toList(), weeks.flatMap { it.days }.filter { it.inMonth }.map { it.date })
    }

    @Test
    fun `weeks are Monday-first rows flagged for the month and today`() {
        val weeks = MonthGrid.build(YearMonth(2026, 12), emptyList(), emptyList(), emptyMap(), today)

        assertEquals(5, weeks.size)
        assertTrue(
            weeks.all { w ->
                w.days.size == 7 &&
                    w.days
                        .first()
                        .date.dayOfWeek.isoDayNumber == 1
            },
        )
        val days = weeks.flatMap { it.days }
        assertEquals((1..31).map { LocalDate(2026, 12, it) }, days.filter { it.inMonth }.map { it.date })
        assertEquals(
            listOf(LocalDate(2026, 11, 30)) + (1..3).map { LocalDate(2027, 1, it) },
            days.filterNot { it.inMonth }.map { it.date },
        )
        assertEquals(listOf(today), days.filter { it.isToday }.map { it.date })
    }

    @Test
    fun `QA-19 a replaced plan's workouts not run while sick are excused, and the week counts what it shows`() {
        // A realign on Mon 7 Dec replaced plan 99: its Thu 3 Dec workout fell on a sick day; Fri 4 Dec's was missed.
        val sick = CalendarEvent(30, "SICK", LocalDate(2026, 12, 3), "Flu", null, null)
        val oldSick =
            CalendarEvent(
                31,
                CalendarEvent.WORKOUT,
                LocalDate(2026, 12, 3),
                "Easy 3.8 mi",
                99,
                555,
                distanceM = 6100.0,
            )
        val oldMissed =
            CalendarEvent(
                32,
                CalendarEvent.WORKOUT,
                LocalDate(2026, 12, 4),
                "Easy 3.7 mi",
                99,
                556,
                distanceM = 6000.0,
            )
        val current = event(33, LocalDate(2026, 12, 8), easy.id)
        val weeks =
            MonthGrid.build(YearMonth(2026, 12), listOf(sick, oldSick, oldMissed, current), emptyList(), mapOf(easy.id to easy), today)

        val entries = weeks.flatMap { w -> w.days.flatMap { it.entries } }.associateBy { it.event?.id }
        assertEquals(EntryState.EXCUSED, entries.getValue(31).state)
        assertEquals("excused", entries.getValue(31).chipMeta(Units.MILES))
        assertEquals(EntryState.MISSED, entries.getValue(32).state, "a replaced plan's workout missed while well stays missed")
        val week = weeks.single { it.monday == LocalDate(2026, 11, 30) }
        // Counted: Fri 4 Dec's missed workout only, its distance read from its event.
        assertEquals(1, week.planned)
        assertEquals(1, week.missed)
        assertEquals(0, week.done)
        assertEquals(6000.0, week.plannedDistanceM, 1e-6)
    }

    @Test
    fun `kept prior-plan workouts show their source without becoming movable`() {
        val kept =
            CalendarEvent(
                40,
                CalendarEvent.WORKOUT,
                today.plusDays(4),
                "Easy 5 mi",
                99,
                501,
                type = "Run",
                distanceM = 5 * METERS_PER_MILE,
            )
        val lingeringAfterStart = kept.copy(id = 41, date = today.plusDays(6), name = "Tempo")
        val cutoff = today.plusDays(5)
        val weeks =
            MonthGrid.build(
                YearMonth(2026, 12),
                listOf(kept, lingeringAfterStart),
                emptyList(),
                emptyMap(),
                today,
                appliedFolderId = 7,
                priorPlanNames = mapOf(99L to "Base plan"),
                priorPlanCutoff = cutoff,
            )
        val entries = weeks.flatMap { it.days }.flatMap { it.entries }.associateBy { it.event?.id }

        assertEquals("From Base plan · Easy 5 mi", entries.getValue(40).title)
        assertNull(entries.getValue(40).workout)
        assertFalse(entries.getValue(40).notApplied)
        assertEquals("Tempo", entries.getValue(41).title, "events on or after the replacement boundary aren't kept old-plan chips")
    }

    @Test
    fun `QA-20 while a move is shown, the week column's planned distance follows the moved session`() {
        // An 8 km easy run on Thu 10 Dec moves to Mon 14 Dec, the next week.
        val easyEvent = event(12, LocalDate(2026, 12, 10), easy.id)
        val weeks = MonthGrid.build(YearMonth(2026, 12), listOf(easyEvent), emptyList(), mapOf(easy.id to easy), today)
        val before = weeks.associate { it.monday to it.plannedDistanceM }
        val move =
            MoveChange(
                easy.id,
                easy.id,
                "Easy",
                LocalDate(2026, 12, 10),
                LocalDate(2026, 12, 14),
            )

        val shown = previewWeeks(weeks, listOf(move)).associate { it.monday to it.plannedDistanceM }

        assertEquals(before.getValue(LocalDate(2026, 12, 7)) - 8000.0, shown.getValue(LocalDate(2026, 12, 7)), 1e-6)
        assertEquals(before.getValue(LocalDate(2026, 12, 14)) + 8000.0, shown.getValue(LocalDate(2026, 12, 14)), 1e-6)
        assertEquals(weeks, previewWeeks(weeks, emptyList()))
    }

    @Test
    fun `events become completed, missed and planned chips with the workout's zone and planned volume`() {
        val done = event(10, LocalDate(2026, 12, 1), easy.id)
        val missed = event(11, LocalDate(2026, 12, 2), tempo.id)
        val planned = event(12, LocalDate(2026, 12, 10), tempo.id)
        val weeks =
            MonthGrid.build(
                YearMonth(2026, 12),
                listOf(done, missed, planned),
                listOf(run("a1", done.date, done.id)),
                listOf(easy, tempo).associateBy { it.id },
                today,
            )

        val entries = weeks.flatMap { w -> w.days.flatMap { it.entries } }.associateBy { it.event?.id }
        assertEquals(EntryState.COMPLETED, entries.getValue(10).state)
        assertEquals("a1", entries.getValue(10).activity?.id)
        assertEquals(Zone.E, entries.getValue(10).zone)
        assertEquals(8000.0, entries.getValue(10).plannedDistanceM)
        // An easy run that states only a distance has no planned time.
        assertNull(entries.getValue(10).plannedTimeSec)
        assertEquals(EntryState.MISSED, entries.getValue(11).state)
        assertEquals(Zone.T, entries.getValue(11).zone)
        // The domain's volume estimate: stated amounts plus the other kind converted at the band midpoint (405 s/mi).
        assertEquals(TEMPO_TIME_SEC, assertNotNull(entries.getValue(11).plannedTimeSec), 0.01)
        assertEquals(TEMPO_DISTANCE_M, assertNotNull(entries.getValue(11).plannedDistanceM), 0.01)
        assertEquals(EntryState.PLANNED, entries.getValue(12).state)
        val first = weeks.first()
        assertEquals(2, first.planned)
        assertEquals(1, first.done)
        assertEquals(1, first.missed)
        assertEquals(8100.0, first.doneDistanceM)
        assertEquals(8000.0 + TEMPO_DISTANCE_M, first.plannedDistanceM, 0.01)
    }

    @Test
    fun `a non-run event uses its parsed duration without changing planned distance totals`() {
        val strength =
            CalendarEvent(
                40,
                CalendarEvent.WORKOUT,
                LocalDate(2026, 12, 9),
                "Strength",
                null,
                null,
                type = "WeightTraining",
                distanceM = 0.0,
                doc = WorkoutDoc(listOf(leaf("Strength", durationSec = 2100))),
            )

        val week =
            MonthGrid.build(YearMonth(2026, 12), listOf(strength), emptyList(), emptyMap(), today).single {
                it.days.any { day -> day.entries.any { it.event?.id == strength.id } }
            }
        val entry = week.days.flatMap { it.entries }.single { it.event?.id == strength.id }

        assertEquals(2100.0, entry.plannedTimeSec)
        assertEquals(0.0, entry.plannedDistanceM)
        assertEquals(0.0, week.plannedDistanceM)
        assertEquals(1, week.planned)
        assertEquals("35 min", entry.chipMeta(Units.MILES))
    }

    @Test
    fun `a run with no planned workout counts in the week's distance but not in its planned or done counts`() {
        val done = event(10, LocalDate(2026, 12, 1), easy.id)
        val weeks =
            MonthGrid.build(
                YearMonth(2026, 12),
                listOf(done),
                listOf(
                    run("a1", done.date, done.id),
                    run("a2", LocalDate(2026, 12, 3), paired = null, distanceM = 5000.0),
                ),
                listOf(easy).associateBy { it.id },
                today,
            )

        val first = weeks.first()
        assertEquals(1, first.planned)
        assertEquals(1, first.done)
        assertEquals(8100.0 + 5000.0, first.doneDistanceM)
        assertEquals(
            EntryState.UNPLANNED,
            first.days
                .single { it.date == LocalDate(2026, 12, 3) }
                .entries
                .single()
                .state,
        )
    }

    @Test
    fun `calendar events that are not workouts are notes and never count as planned`() {
        val workout = event(10, LocalDate(2026, 12, 2), easy.id)
        val note = CalendarEvent(11, "NOTE", LocalDate(2026, 12, 2), "Physio", null, null)
        val race = CalendarEvent(12, "RACE_A", LocalDate(2026, 12, 6), "Parkrun", null, null)
        val weeks = MonthGrid.build(YearMonth(2026, 12), listOf(workout, note, race), emptyList(), mapOf(easy.id to easy), today)

        val entries = weeks.flatMap { w -> w.days.flatMap { it.entries } }.associateBy { it.event?.id }
        assertEquals(EntryState.NOTE, entries.getValue(11).state)
        assertEquals(EntryState.NOTE, entries.getValue(12).state)
        assertTrue(entries.getValue(12).race)
        val first = weeks.first()
        assertEquals(1, first.planned)
        assertEquals(1, first.missed)
        assertEquals(0, first.done)
    }

    @Test
    fun `a workout run the day after the grid ends is completed, and its run is not an unplanned chip in the next grid`() {
        // February 2027's grid ends on Sunday the 28th; the workout on that day is run and paired on Monday March 1.
        val sunday = event(30, LocalDate(2027, 2, 28), easy.id)
        val monday = run("a30", LocalDate(2027, 3, 1), sunday.id)
        val later = LocalDate(2027, 3, 3)

        val february = MonthGrid.build(YearMonth(2027, 2), listOf(sunday), listOf(monday), mapOf(easy.id to easy), later)
        val march = MonthGrid.build(YearMonth(2027, 3), listOf(sunday), listOf(monday), mapOf(easy.id to easy), later)

        val chip =
            february
                .last()
                .days
                .last()
                .entries
                .single()
        assertEquals(EntryState.COMPLETED, chip.state)
        assertEquals("a30", chip.activity?.id)
        assertEquals(0, february.last().missed)
        assertTrue(march.flatMap { w -> w.days.flatMap { it.entries } }.isEmpty())
        // The run still counts toward the distance of the week it was run in.
        assertEquals(8100.0, march.first().doneDistanceM)
    }

    @Test
    fun `a run paired with no listed event is an unplanned chip, and an unknown workout has no zone`() {
        val unknown = event(20, LocalDate(2026, 12, 3), workoutId = 99)
        val entries =
            MonthGrid.entries(listOf(unknown), listOf(run("a9", LocalDate(2026, 12, 4), paired = 777)), emptyMap(), today)

        assertNull(entries.single { it.event?.id == 20L }.zone)
        val unplanned = entries.single { it.state == EntryState.UNPLANNED }
        assertEquals("a9", unplanned.activity?.id)
        assertEquals(LocalDate(2026, 12, 4), unplanned.date)
    }

    @Test
    fun `a Strava stub is a neutral activity chip, never a run, and leaves its day's workout missed (user report 2026-12-05)`() {
        // intervals.icu shares a Strava import as a stub: its id, start, source and a note, no type, name or figures.
        val stub =
            DtoMapping.activity(
                IntervalsJson.decodeFromString(
                    ActivityDto.serializer(),
                    """{"id":"i700001","start_date_local":"2026-12-01T18:00:00","source":"STRAVA",""" +
                        """"_note":"STRAVA activities are not available via the API"}""",
                ),
                null,
            )
        val day = stub.startDateLocal.date
        val workout = event(10, day, easy.id)

        val weeks = MonthGrid.build(YearMonth(2026, 12), listOf(workout), listOf(stub), mapOf(easy.id to easy), today)

        val entries =
            weeks
                .first()
                .days
                .single { it.date == day }
                .entries
        assertEquals(EntryState.MISSED, entries.single { it.event?.id == 10L }.state)
        val chip = entries.single { it.event == null }
        assertEquals(Triple(EntryState.UNSHARED, UNSHARED_TITLE, "i700001"), Triple(chip.state, chip.title, chip.activity?.id))
        assertEquals(Triple("Activity", ChipLook.PLANNED, null), Triple(chip.kindLabel, chip.look, chip.chipMeta(Units.MILES)))
        assertEquals(listOf(1, 0, 1), weeks.first().let { listOf(it.planned, it.done, it.missed) })
        assertEquals(0.0, weeks.first().doneDistanceM)
    }

    @Test
    fun `strides alone leave an easy run easy`() {
        val strides =
            PlanWorkout(
                3,
                7,
                1,
                "Easy + strides",
                null,
                WorkoutDoc(listOf(leaf("easy", 6000.0), RepeatBlock(6, listOf(leaf("strides", durationSec = 20))))),
            )
        assertEquals(Zone.E, WorkoutClassifier.mainZone(strides.doc!!.steps))
    }

    private fun spanEvent(
        id: Long,
        category: String,
        first: LocalDate,
        last: LocalDate,
        name: String = "Event $id",
    ) = CalendarEvent(
        id,
        category,
        first,
        name,
        null,
        null,
        lastDate = last,
        description = "note $id",
    )

    private val december = YearMonth(2026, 12)

    /** The days of [weeks] carrying span event [id]. */
    private fun daysWith(
        weeks: List<CalendarWeek>,
        id: Long,
    ) = weeks.flatMap { it.days }.filter { day -> day.spans.any { it.span.eventId == id } }.map { it.date }

    private fun dates(
        first: LocalDate,
        last: LocalDate,
    ) = generateSequence(first) { it.plusDays(1) }.takeWhile { it <= last }.toList()

    @Test
    fun `a span shows on every covered day inside a week row, across rows and across a month boundary (§0b AC 24)`() {
        val inRow = spanEvent(30, "SICK", LocalDate(2026, 12, 2), LocalDate(2026, 12, 4))
        val acrossRows = spanEvent(31, "INJURED", LocalDate(2026, 12, 12), LocalDate(2026, 12, 15))
        val acrossMonths = spanEvent(32, "HOLIDAY", LocalDate(2026, 11, 26), LocalDate(2027, 1, 2))
        val weeks = MonthGrid.build(december, listOf(inRow, acrossRows, acrossMonths), emptyList(), emptyMap(), today)

        assertEquals(dates(inRow.date, inRow.lastDate), daysWith(weeks, 30))
        assertEquals(dates(acrossRows.date, acrossRows.lastDate), daysWith(weeks, 31))
        // The grid runs 30 Nov to 3 Jan, so it shows the holiday from its first visible day to its last day.
        assertEquals(dates(LocalDate(2026, 11, 30), acrossMonths.lastDate), daysWith(weeks, 32))
        val january = MonthGrid.build(YearMonth(2027, 1), listOf(acrossMonths), emptyList(), emptyMap(), today)
        assertEquals(dates(LocalDate(2026, 12, 28), acrossMonths.lastDate), daysWith(january, 32))
    }

    @Test
    fun `span entries are labelled by category with the event name, never as a calendar note (§0b AC 25)`() {
        val day = LocalDate(2026, 12, 3)
        val events =
            listOf(
                spanEvent(40, "HOLIDAY", day, day, "Lisbon"),
                spanEvent(41, "SICK", day, day.plusDays(1), "Flu"),
                spanEvent(42, "INJURED", day.minusDays(1), day, "Calf strain"),
            )
        val weeks = MonthGrid.build(december, events, emptyList(), emptyMap(), today)
        val onDay = weeks.flatMap { it.days }.single { it.date == day }

        // One entry each, INJURED then SICK then HOLIDAY.
        assertEquals(listOf("Injured · Calf strain", "Sick · Flu", "Holiday · Lisbon"), onDay.spans.map { it.label })
        // No span event is a note chip.
        assertTrue(weeks.flatMap { w -> w.days.flatMap { it.entries } }.isEmpty())
        val unnamed = SpanEntry(CalendarSpan(42, SpanKind.INJURED, day, day, "", " "), day)
        assertEquals("Injured", unnamed.label)
        assertEquals("Injured", unnamed.title)
        assertNull(unnamed.note)
        // A one-day span's detail shows its one date.
        assertEquals("Thu 3 Dec", unnamed.dates)
    }

    @Test
    fun `a span bar is named on its first day and at the start of each week row it continues into`() {
        // Thursday 10 Dec to Tuesday 22 Dec: three week rows.
        val injury = spanEvent(45, "INJURED", LocalDate(2026, 12, 10), LocalDate(2026, 12, 22), "Calf strain")
        val pieces = MonthGrid.build(december, listOf(injury), emptyList(), emptyMap(), today).flatMap { w -> w.days.flatMap { it.spans } }

        assertEquals(
            listOf(LocalDate(2026, 12, 10), LocalDate(2026, 12, 14), LocalDate(2026, 12, 21)),
            pieces.filter { it.showsLabel }.map { it.date },
        )
        assertEquals(listOf(LocalDate(2026, 12, 10)), pieces.filter { it.starts }.map { it.date })
        assertEquals(listOf(LocalDate(2026, 12, 22)), pieces.filter { it.ends }.map { it.date })
        assertEquals("Calf strain", pieces.first().title)
        assertEquals("note 45", pieces.first().note)
    }

    @Test
    fun `a span that started 120 days before the grid and still runs shows on every visible day (§0b AC 26)`() {
        val (first, last) = MonthGrid.span(december)
        val long = spanEvent(50, "INJURED", first.minusDays(120), last.plusDays(10))
        val weeks = MonthGrid.build(december, listOf(long), emptyList(), emptyMap(), today)

        assertEquals(dates(first, last), daysWith(weeks, 50))
    }

    @Test
    fun `notes and other categories give one chip on their start date and races give race chips (§0b AC 27)`() {
        val start = LocalDate(2026, 12, 7)
        val events =
            listOf(
                spanEvent(60, "NOTE", start, start.plusDays(3), "Physio week"),
                spanEvent(61, "SEASON_START", start, start.plusDays(1), "Winter base"),
                CalendarEvent(62, "RACE_A", start.plusDays(5), "Half", null, null),
                CalendarEvent(63, "RACE_B", start.plusDays(6), "10K", null, null),
                CalendarEvent(64, "RACE_C", start.plusDays(7), "Parkrun", null, null),
            )
        val entries =
            MonthGrid
                .build(december, events, emptyList(), emptyMap(), today)
                .flatMap { w -> w.days.flatMap { it.entries } }

        assertEquals(listOf(start, start), entries.filter { it.event?.id in setOf(60L, 61L) }.map { it.date })
        assertTrue(entries.filter { it.event?.id in setOf(60L, 61L) }.all { it.state == EntryState.NOTE && !it.race })
        assertEquals(listOf(62L, 63L, 64L), entries.filter { it.race }.map { it.event?.id })
    }

    @Test
    fun `a planned workout on a sick or injured day is de-emphasised, on a holiday-only day it is not (§0b AC 28, 29)`() {
        val injuredDay = LocalDate(2026, 12, 10)
        val sickDay = LocalDate(2026, 12, 11)
        val holidayDay = LocalDate(2026, 12, 12)
        val plainDay = LocalDate(2026, 12, 13)
        // Before today: a missed workout on a sick day, and a note, a race and an unplanned run on an injured day.
        val pastSickDay = LocalDate(2026, 12, 7)
        val pastInjuredDay = LocalDate(2026, 12, 8)
        val events =
            listOf(
                event(70, injuredDay, easy.id),
                event(71, sickDay, easy.id),
                event(72, holidayDay, easy.id),
                event(73, plainDay, easy.id),
                spanEvent(74, "INJURED", injuredDay, injuredDay),
                spanEvent(75, "SICK", sickDay, sickDay),
                spanEvent(76, "HOLIDAY", holidayDay, holidayDay),
                event(77, pastSickDay, easy.id),
                spanEvent(78, "SICK", pastSickDay, pastSickDay),
                spanEvent(79, "INJURED", pastInjuredDay, pastInjuredDay),
                CalendarEvent(80, "NOTE", pastInjuredDay, "Physio", null, null),
                CalendarEvent(81, "RACE_A", pastInjuredDay, "Half", null, null),
            )
        val all =
            MonthGrid
                .build(december, events, listOf(run("u1", pastInjuredDay, null)), mapOf(easy.id to easy), today)
                .flatMap { w -> w.days.flatMap { it.entries } }
        val entries = all.associateBy { it.event?.id }

        assertEquals(EntryState.PLANNED, entries.getValue(70).state)
        assertTrue(entries.getValue(70).deEmphasised)
        assertTrue(entries.getValue(71).deEmphasised)
        assertEquals(false, entries.getValue(72).deEmphasised)
        assertEquals(false, entries.getValue(73).deEmphasised)
        assertEquals(EntryState.MISSED, entries.getValue(77).state)
        assertTrue(entries.getValue(77).deEmphasised)
        // Only workouts are dimmed: a note, a race marker and a run with no planned workout stay as they are.
        val onInjuredDay = all.filter { it.date == pastInjuredDay }
        assertEquals(setOf(EntryState.NOTE, EntryState.UNPLANNED), onInjuredDay.map { it.state }.toSet())
        assertEquals(3, onInjuredDay.size)
        assertTrue(onInjuredDay.none { it.deEmphasised })
    }

    @Test
    fun `a planned workout is dimmed only under a LIMITED or UNAVAILABLE sick or injured span (AC 20)`() {
        val days = (14..18).map { LocalDate(2026, 12, it) }
        val events =
            listOf(
                spanEvent(90, "SICK", days[0], days[0]).copy(trainingAvailability = "NORMAL"),
                spanEvent(91, "INJURED", days[1], days[1]).copy(trainingAvailability = "NORMAL"),
                spanEvent(92, "SICK", days[2], days[2]).copy(trainingAvailability = "LIMITED", maxTrainingTimeSec = 1800),
                spanEvent(93, "INJURED", days[3], days[3]).copy(trainingAvailability = "UNAVAILABLE"),
                // No availability on the event: UNAVAILABLE, dimmed as before.
                spanEvent(94, "INJURED", days[4], days[4]),
            ) + days.mapIndexed { i, day -> event(100L + i, day, easy.id) }
        val entries =
            MonthGrid
                .build(december, events, emptyList(), mapOf(easy.id to easy), today)
                .flatMap { w -> w.days.flatMap { it.entries } }
                .associateBy { it.event?.id }

        assertEquals(listOf(false, false, true, true, true), (100L..104L).map { entries.getValue(it).deEmphasised })
    }

    @Test
    fun `a prefs away period shows on every visible day it covers, labelled Away with its note and hatched (AC 21)`() {
        // Thursday 24 Dec through Tuesday 5 Jan: two week rows and a month boundary.
        val away =
            DtoMapping.awaySpans(
                listOf(
                    AwayPeriodRecord("2026-12-24", "2027-01-05", note = "trip"),
                    AwayPeriodRecord("2026-12-08", "2026-12-09"),
                ),
            )
        val trip = away.first().eventId
        val weeks = MonthGrid.build(december, emptyList(), emptyList(), emptyMap(), today, away)
        val january = MonthGrid.build(YearMonth(2027, 1), emptyList(), emptyList(), emptyMap(), today, away)

        // December's grid ends on Sunday 3 Jan; January's starts on Monday 28 Dec.
        assertEquals(dates(LocalDate(2026, 12, 24), LocalDate(2027, 1, 3)), daysWith(weeks, trip))
        assertEquals(dates(LocalDate(2026, 12, 28), LocalDate(2027, 1, 5)), daysWith(january, trip))
        val pieces = (weeks + january).flatMap { w -> w.days.flatMap { it.spans } }
        assertEquals(setOf("Away · trip", "Away"), pieces.map { it.label }.toSet())
        assertEquals(listOf("Away"), pieces.filter { it.span.eventId == away.last().eventId }.map { it.label }.distinct())
        assertTrue(pieces.all { it.hatched && !it.light && it.span.kind == SpanKind.AWAY })
        for (colors in listOf(DarkExtended, LightExtended)) {
            assertTrue(pieces.all { colors.span(it.span.kind) == colors.spanHoliday })
        }
        // A HOLIDAY event on an away day shows too, before the away period; only the away period is hatched.
        val holiday = spanEvent(95, "HOLIDAY", LocalDate(2026, 12, 24), LocalDate(2026, 12, 24), "Lisbon")
        val both =
            MonthGrid
                .build(december, listOf(holiday), emptyList(), emptyMap(), today, away)
                .flatMap { it.days }
                .single { it.date == holiday.date }
                .spans
        assertEquals(listOf("Holiday · Lisbon" to false, "Away · trip" to true), both.map { it.label to it.hatched })
    }

    @Test
    fun `a span carries its availability, NORMAL light, LIMITED names its cap, UNAVAILABLE is unchanged (AC 22)`() {
        val day = LocalDate(2026, 12, 15)

        fun entry(
            availability: String?,
            capSec: Int? = null,
            sports: List<String>? = null,
        ) = MonthGrid
            .build(
                december,
                listOf(
                    spanEvent(96, "SICK", day, day, "Flu").copy(
                        trainingAvailability = availability,
                        maxTrainingTimeSec = capSec,
                        canTrainSports = sports,
                    ),
                ),
                emptyList(),
                emptyMap(),
                today,
            ).flatMap { it.days }
            .single { it.date == day }
            .spans
            .single()

        assertEquals("Sick · Flu" to true, entry("NORMAL").let { it.label to it.light })
        assertEquals("Sick · Flu · Limited" to false, entry("LIMITED").let { it.label to it.light })
        assertEquals("Sick · Flu · Limited ≤ 45 min", entry("LIMITED", capSec = 2700).label)
        assertEquals("Sick · Flu · Limited", entry("LIMITED", sports = listOf("Run", "Ride")).label)
        // Limited to sports that are not running is UNAVAILABLE for a runner (AC 12).
        assertEquals("Sick · Flu" to false, entry("LIMITED", capSec = 2700, sports = listOf("Ride")).let { it.label to it.light })
        assertEquals("Sick · Flu" to false, entry("UNAVAILABLE").let { it.label to it.light })
        assertEquals("Sick · Flu" to false, entry(null).let { it.label to it.light })
        assertTrue(listOf("NORMAL", "LIMITED", "UNAVAILABLE").none { entry(it).hatched })
        // A prefs Limited period: its note, then its cap.
        val limited = DtoMapping.awaySpans(listOf(AwayPeriodRecord("$day", "$day", "LIMITED", maxMinutes = 45, note = "trip")))
        val away = SpanEntry(limited.single(), day)
        assertEquals("Away · trip · Limited ≤ 45 min", away.label)
        assertEquals("Away · Limited ≤ 45 min", SpanEntry(limited.single().copy(note = null), day).label)
        assertFalse(away.light)
        assertTrue(SpanEntry(limited.single().copy(availability = Availability.NORMAL), day).light)
    }

    @Test
    fun `availability AC 58 a span named after its type is labelled without the name`() {
        val day = LocalDate(2026, 12, 8)
        val label = { name: String, availability: Availability, capSec: Int? ->
            SpanEntry(CalendarSpan(1, SpanKind.SICK, day, day, name, null, availability, capSec), day).label
        }

        assertEquals("Sick", label("Sick", Availability.UNAVAILABLE, null))
        assertEquals("Sick · Limited ≤ 45 min", label(" sick ", Availability.LIMITED, 2700))
        assertEquals("Sick · Sickness", label("Sickness", Availability.UNAVAILABLE, null))
    }

    @Test
    fun `the drawer lists each step with its zone and pace, a repeat as one N × row (SPEC AC 109)`() {
        val jog = LeafStep("jog", 180, null, null, null, StepIntensity.REST)
        val doc =
            WorkoutDoc(
                listOf(
                    leaf("warm up", 3218.688),
                    RepeatBlock(3, listOf(leaf("I", durationSec = 240), jog)),
                    leaf("strides", durationSec = 20),
                ),
            )

        assertEquals(
            listOf(
                StepRow(Zone.E, "2 mi warm up", "6:40–6:50 /mi"),
                StepRow(Zone.I, "3 × 4 min I, 3 min jog", "6:40–6:50 /mi"),
                StepRow(Zone.STRIDE, "20 s strides", "6:40–6:50 /mi"),
            ),
            stepRows(doc, Units.MILES),
        )
        assertEquals("3.22 km warm up", stepRows(doc, Units.KILOMETRES).first().label)
        assertTrue(stepRows(null, Units.MILES).isEmpty())
    }

    @Test
    fun `a paced time step read back with a derived distance and no unit lists its time, not the distance (SPEC AC 104, 109)`() {
        // As DtoMapping reads intervals.icu's steps back: a time step carries a derived distance and no unit.
        val subT = LeafStep("sub-T", 360, 1500.0, null, PaceBand(390.0, 398.0), StepIntensity.INTERVAL)
        val walk = LeafStep("walk back", 60, 120.0, null, PaceBand(900.0, 1200.0), StepIntensity.REST)
        val warmUp = LeafStep("warm up", 1200, 3300.0, null, PaceBand(560.0, 610.0), StepIntensity.WARMUP)
        val singles = WorkoutDoc(listOf(warmUp, RepeatBlock(6, listOf(subT, walk))))
        val danielsJog = LeafStep("jog", 120, 290.0, null, PaceBand(560.0, 610.0), StepIntensity.REST)
        val tRep = LeafStep("T", null, 1609.344, DistanceUnit.MI, PaceBand(425.0, 435.0), StepIntensity.INTERVAL)
        val daniels = WorkoutDoc(listOf(RepeatBlock(3, listOf(tRep, danielsJog))))

        assertEquals(
            listOf(
                StepRow(Zone.E, "20 min warm up", "9:20–10:10 /mi"),
                StepRow(Zone.SUB_T, "6 × 6 min sub-T, 1 min walk back", "6:30–6:38 /mi"),
            ),
            stepRows(singles, Units.MILES),
        )
        val singlesWithWalk = singles.copy(steps = listOf(warmUp, RepeatBlock(6, listOf(subT, walk.copy(label = StepLabels.WALK)))))
        assertEquals("6 × 6 min sub-T, 1 min walk", stepRows(singlesWithWalk, Units.MILES).last().label)
        assertEquals(listOf(StepRow(Zone.T, "3 × 1 mi T, 2 min jog", "7:05–7:15 /mi")), stepRows(daniels, Units.MILES))
    }

    @Test
    fun `a step written in km stays metric in miles, in metres only below 1 km, and a step in kilometres reads alike`() {
        val jog = LeafStep("jog", 60, null, null, PaceBand(560.0, 610.0), StepIntensity.REST)

        fun reps(metres: Double) =
            WorkoutDoc(
                listOf(
                    RepeatBlock(
                        2,
                        listOf(LeafStep("T", null, metres, DistanceUnit.KM, PaceBand(425.0, 435.0), StepIntensity.INTERVAL), jog),
                    ),
                ),
            )
        val quarter = WorkoutDoc(listOf(LeafStep("R", null, 402.336, DistanceUnit.MI, PaceBand(330.0, 340.0), StepIntensity.INTERVAL)))

        assertEquals("2 × 1 km T, 1 min jog", stepRows(reps(1000.0), Units.MILES).single().label)
        assertEquals("2 × 1.2 km T, 1 min jog", stepRows(reps(1200.0), Units.MILES).single().label)
        assertEquals("2 × 400 m T, 1 min jog", stepRows(reps(400.0), Units.MILES).single().label)
        assertEquals("2 × 1 km T, 1 min jog", stepRows(reps(1000.0), Units.KILOMETRES).single().label)
        assertEquals("0.25 mi R", stepRows(quarter, Units.MILES).single().label)
        assertEquals("402 m R", stepRows(quarter, Units.KILOMETRES).single().label)
    }

    @Test
    fun `a repeat row takes its zone and pace from its work step wherever it sits, and its fallbacks (SPEC AC 109)`() {
        val jog = LeafStep("jog", 180, null, null, PaceBand(560.0, 610.0), StepIntensity.REST)
        val rep = LeafStep("R", 30, null, null, PaceBand(330.0, 340.0), StepIntensity.INTERVAL)
        val steady = LeafStep("steady", 90, null, null, PaceBand(450.0, 460.0), StepIntensity.ACTIVE)
        val bare = LeafStep(null, null, null, null, null, StepIntensity.COOLDOWN)
        val doc =
            WorkoutDoc(
                listOf(
                    RepeatBlock(4, listOf(jog, rep)),
                    RepeatBlock(2, listOf(jog, steady)),
                    RepeatBlock(3, listOf(jog)),
                    RepeatBlock(2, emptyList()),
                    bare,
                ),
            )

        assertEquals(
            listOf(
                StepRow(Zone.R, "4 × 3 min jog, 30 s R", "5:30–5:40 /mi"),
                StepRow(Zone.E, "2 × 3 min jog, 1:30 min steady", "7:30–7:40 /mi"),
                StepRow(Zone.REST, "3 × 3 min jog", "9:20–10:10 /mi"),
                StepRow(null, "2 × ", null),
                StepRow(Zone.E, "cooldown", null),
            ),
            stepRows(doc, Units.MILES),
        )
    }

    @Test
    fun `the workout profile has a block per step run, repeats expanded, timed at its pace (SPEC AC 109)`() {
        val bars = profileBars(tempo.doc)

        assertEquals(listOf(Zone.E, Zone.T, Zone.T), bars.map { it.first })
        assertEquals(3000.0 / 1609.344 * 405, bars[0].second, 1e-9)
        assertEquals(listOf(900.0, 900.0), bars.drop(1).map { it.second })
        assertTrue(profileBars(null).isEmpty())
        // A step with neither a time nor a paced distance has no block.
        assertTrue(profileBars(WorkoutDoc(listOf(LeafStep("easy", null, 1000.0, null, null, StepIntensity.ACTIVE)))).isEmpty())
    }

    @Test
    fun `the docked drawer opens on today's workout, else the next, only in today's month (CA-12)`() {
        val workouts = mapOf(easy.id to easy, tempo.id to tempo)
        val later = listOf(event(1, today.plusDays(2), easy.id), event(2, today.plusDays(5), tempo.id))
        val december = MonthGrid.build(YearMonth(2026, 12), later, emptyList(), workouts, today)

        assertEquals(1L, defaultEntry(december, today)?.event?.id)
        val withToday = MonthGrid.build(YearMonth(2026, 12), later + event(3, today, tempo.id), emptyList(), workouts, today)
        assertEquals(3L, defaultEntry(withToday, today)?.event?.id)
        assertNull(defaultEntry(MonthGrid.build(YearMonth(2027, 2), later, emptyList(), workouts, today), today))
    }

    @Test
    fun `the docked drawer's default skips workouts before today, missed or done, and today's unplanned run (CA-12)`() {
        val workouts = mapOf(easy.id to easy, tempo.id to tempo)
        val earlier = listOf(event(4, today.minusDays(3), easy.id), event(5, today.minusDays(1), easy.id))
        val later = listOf(event(1, today.plusDays(2), easy.id), event(2, today.plusDays(5), tempo.id))
        // Yesterday's workout was run; the one three days ago was missed.
        val runs = listOf(run("done", today.minusDays(1), 5L))

        val december = MonthGrid.build(YearMonth(2026, 12), earlier + later, runs, workouts, today)
        assertEquals(EntryState.MISSED, december.flatMap { w -> w.days.flatMap { it.entries } }.single { it.event?.id == 4L }.state)
        assertEquals(1L, defaultEntry(december, today)?.event?.id)
        val withToday = MonthGrid.build(YearMonth(2026, 12), earlier + later + event(3, today, tempo.id), runs, workouts, today)
        assertEquals(3L, defaultEntry(withToday, today)?.event?.id)

        // A run today with no planned workout is not a workout to open; the next planned one, two days on, is.
        val unplannedToday = MonthGrid.build(YearMonth(2026, 12), earlier + later, runs + run("extra", today, null), workouts, today)
        assertEquals(EntryState.UNPLANNED, unplannedToday.flatMap { w -> w.days.flatMap { it.entries } }.single { it.date == today }.state)
        assertEquals(1L, defaultEntry(unplannedToday, today)?.event?.id)
    }

    @Test
    fun `a workout's text shows from the start only without a structured doc, an empty doc keeps it behind the toggle (SPEC AC 109)`() {
        assertTrue(showsTextAtFirst(null))
        assertFalse(showsTextAtFirst(tempo.doc))
        val empty = WorkoutDoc(emptyList())
        assertTrue(stepRows(empty, Units.MILES).isEmpty())
        assertFalse(showsTextAtFirst(empty))
    }

    @Test
    fun `the intervals-icu link is for an entry with a run, by the run's activity id, never the event id (SPEC AC 110)`() {
        val workouts = mapOf(easy.id to easy)
        val events = listOf(event(501, today.minusDays(2), easy.id), event(502, today.minusDays(1), easy.id), event(503, today, easy.id))
        val runs = listOf(run("i123", today.minusDays(2), 501L), run("i456", today.minusDays(4), null))
        val entries =
            MonthGrid
                .build(YearMonth(2026, 12), events, runs, workouts, today)
                .flatMap { w -> w.days.flatMap { it.entries } }

        val completed = entries.single { it.event?.id == 501L }
        assertEquals(EntryState.COMPLETED, completed.state)
        assertEquals("https://intervals.icu/activities/i123", CalendarHolder.activityUrl(completed))
        val unplanned = entries.single { it.state == EntryState.UNPLANNED }
        assertEquals("https://intervals.icu/activities/i456", CalendarHolder.activityUrl(unplanned))
        assertEquals(EntryState.MISSED, entries.single { it.event?.id == 502L }.state)
        assertNull(CalendarHolder.activityUrl(entries.single { it.event?.id == 502L }))
        assertEquals(EntryState.PLANNED, entries.single { it.event?.id == 503L }.state)
        assertNull(CalendarHolder.activityUrl(entries.single { it.event?.id == 503L }))
    }

    @Test
    fun `the plan picker names the folder and its recorded method (CA-6)`() {
        val folder = FolderSnapshot(7, "Spring Half", null)

        assertEquals("Spring Half · Daniels", pickerLabel(folder, MethodId.DANIELS))
        assertEquals("Spring Half", pickerLabel(folder, null))
    }

    @Test
    fun `move AC 11 and 12 an unapplied plan's workouts are Not applied chips, every plan's workout events are left out`() {
        val note = CalendarEvent(30, "NOTE", today, "Physio", null, null)
        val manual = CalendarEvent(31, CalendarEvent.WORKOUT, today, "Own run", null, null)
        val otherPlan = event(32, today.plusDays(1), 99)
        val unapplied =
            UnappliedPlan(8, listOf(easy.copy(folderId = 8) to today.plusDays(2), tempo.copy(folderId = 8) to today.plusDays(3)))

        val entries =
            MonthGrid
                .build(
                    YearMonth(2026, 12),
                    listOf(note, manual, otherPlan),
                    listOf(run("r1", today, 32)),
                    emptyMap(),
                    today,
                    unapplied = unapplied,
                ).flatMap { w -> w.days.flatMap { it.entries } }

        val chips = entries.filter { it.notApplied }
        assertEquals(listOf(1L to today.plusDays(2), 2L to today.plusDays(3)), chips.map { it.workout?.id to it.date })
        assertTrue(chips.all { it.state == EntryState.PLANNED && it.event == null && it.plannedDistanceM != null })
        assertEquals("5.0 mi · Not applied", chips.first().chipMeta(Units.MILES))
        assertTrue(entries.none { it.event?.id == 32L })
        assertEquals(listOf(30L, 31L), entries.mapNotNull { it.event?.id }.sorted())
        // The run paired with the left-out event shows as that workout done, on its own date, not as a run off the plan.
        val done = entries.single { it.activity?.id == "r1" }
        assertEquals(EntryState.COMPLETED to "Event 32", done.state to done.title)
        assertFalse(done.fromAppliedPlan)
        // A rebuilt chip is the same chip, by its workout.
        assertTrue(chips.first().sameAs(chips.first().copy(title = "Renamed")))
        assertFalse(chips.first().sameAs(chips.last()))
    }

    @Test
    fun `move AC 12 a run of the applied plan's left-out event is done from the applied plan, and its week's done count stays`() {
        val applied = event(40, today.minusDays(1), 1)
        val runs = listOf(run("r1", today.minusDays(1), 40))
        val month = YearMonth(2026, 12)
        val appliedView = MonthGrid.build(month, listOf(applied), runs, mapOf(1L to easy), today)
        val unapplied = UnappliedPlan(8, listOf(tempo.copy(folderId = 8) to today.plusDays(3)), appliedFolderId = 7)

        val unappliedView = MonthGrid.build(month, listOf(applied), runs, emptyMap(), today, unapplied = unapplied)

        val done = unappliedView.flatMap { w -> w.days.flatMap { it.entries } }.single { it.activity?.id == "r1" }
        assertEquals(EntryState.COMPLETED to "Event 40", done.state to done.title)
        assertTrue(done.fromAppliedPlan)
        assertNull(done.event)
        assertEquals(1, appliedView.sumOf { it.done })
        assertEquals(appliedView.map { it.done }, unappliedView.map { it.done })
    }

    @Test
    fun `SICK, INJURED and HOLIDAY have distinct theme roles that DESIGN md documents (§0b AC 31)`() {
        val design = RepoFiles.read("docs/DESIGN.md")
        listOf("spanSick", "spanInjured", "spanHoliday", "hairline").forEach { assertTrue("`$it`" in design, "DESIGN.md names $it") }
        // Theme.kt holds the values; the doc names roles only, so it cannot drift from them.
        assertNull(Regex("#[0-9A-Fa-f]{6}|\\d+ ?%").find(design)?.value)
        for (colors in listOf(DarkExtended, LightExtended)) {
            val roles = listOf(SpanKind.SICK, SpanKind.INJURED, SpanKind.HOLIDAY).map { colors.span(it) }
            assertEquals(roles.size, roles.toSet().size)
            assertEquals(listOf(colors.spanSick, colors.spanInjured, colors.spanHoliday), roles)
            // An away period from the preferences is shown as a holiday is.
            assertEquals(colors.spanHoliday, colors.span(SpanKind.AWAY))
        }
    }

    private companion object {
        // Tempo: a 3000 m warm-up at 405 s/mi, then 2 × 900 s.
        const val TEMPO_TIME_SEC = 3000.0 / 1609.344 * 405 + 1800
        const val TEMPO_DISTANCE_M = 3000.0 + 1800.0 / 405 * 1609.344
    }
}
