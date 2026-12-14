package com.runningcoach.ui

import androidx.compose.ui.unit.dp
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.ClassifiedWorkout
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MISSING
import com.runningcoach.domain.MetricReading
import com.runningcoach.domain.NormalRange
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.PlanPhaseName.BASE
import com.runningcoach.domain.PlanPhaseName.BUILD
import com.runningcoach.domain.PlanPhaseName.PEAK
import com.runningcoach.domain.PlanPhaseName.TAPER
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.Readiness
import com.runningcoach.domain.ReadinessVerdict
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.SinglesMethod
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.WeekVolume
import com.runningcoach.domain.WellnessMetric
import com.runningcoach.domain.WellnessSeries
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.Zone
import com.runningcoach.ui.DesktopSuggestionsSession
import com.runningcoach.ui.components.BarKind
import com.runningcoach.ui.theme.Spacing
import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class DashboardFiguresTest {
    private val today = LocalDate(2027, 3, 3)
    private val monday = LocalDate(2027, 3, 1)

    private fun entry(
        date: LocalDate,
        state: EntryState,
        plannedM: Double? = null,
    ) = DayEntry(
        date,
        "Workout",
        state,
        null,
        false,
        plannedM,
        null,
        CalendarEvent(
            date.toEpochDays(),
            if (state ==
                EntryState.NOTE
            ) {
                "NOTE"
            } else {
                CalendarEvent.WORKOUT
            },
            date,
            "",
            null,
            null,
        ),
        null,
        null,
    )

    private fun context(
        thisWeek: List<DayEntry>,
        planId: Long? = 7,
    ) = PlanContext(planId, "Plan", thisWeek, thisWeek.filter { it.date >= today && it.state.planned }, emptyList(), emptyMap())

    @Test
    fun `a wellness tile's baseline is the mean of the 21 days before the latest value and the change reads in the field's terms`() {
        val points = (0..30L).map { today.minusDays(30 - it) to 50.0 } + (today.plusDays(1) to 60.0)
        val sleep =
            (0..5L).map { today.minusDays(5 - it) to 27000.0 } + (today.plusDays(1) to 26280.0)
        val tiles =
            wellnessSummaries(
                listOf(WellnessSeries("restingHR", points), WellnessSeries("sleepSecs", sleep), WellnessSeries("hrv", emptyList())),
            )

        assertEquals(listOf("Resting heart rate", "Sleep"), tiles.map { it.field.title })
        val hr = tiles[0]
        assertEquals(50.0, hr.baseline)
        assertEquals("+10 bpm", hr.changeText)
        // Resting heart rate is better lower, so a rise is not an improvement.
        assertEquals(false, hr.improving)
        assertEquals(SPARK_DAYS, hr.spark.size)
        assertEquals("−12m", tiles[1].changeText)
        assertEquals(false, tiles[1].improving)
    }

    @Test
    fun `a tile with one value has no baseline`() {
        val tile = wellnessSummaries(listOf(WellnessSeries("hrv", listOf(today to 55.0)))).single()

        assertNull(tile.baseline)
        assertNull(tile.changeText)
        assertNull(tile.improving)
    }

    @Test
    fun `the week sentence counts planned workouts only, the distance still to go from today and the missed ones`() {
        val plan =
            context(
                listOf(
                    entry(monday, EntryState.COMPLETED, 8000.0),
                    entry(monday.plusDays(1), EntryState.MISSED, 6000.0),
                    entry(today, EntryState.PLANNED, 10000.0),
                    entry(today.plusDays(2), EntryState.PLANNED, 5000.0),
                    entry(today, EntryState.NOTE),
                ),
            )
        val state = DashboardState(today = today, weeks = listOf(WeekVolume(monday, 8000.0, 2400, 1)), plan = plan)

        val progress = state.weekProgress

        assertEquals(WeekProgress(runs = 1, planned = 4, done = 1, missed = 1, toGoM = 15000.0), progress)
        assertEquals("1 of 4 planned runs done, 9.3 mi to go. 1 missed.", progress.sentence(Units.MILES))
        assertEquals("No runs yet this week.", WeekProgress(0, 0, 0, 0, 0.0).sentence(Units.MILES))
        assertEquals("2 runs so far this week.", WeekProgress(2, 0, 0, 0, 0.0).sentence(Units.MILES))
    }

    @Test
    fun `an injury or illness covering today leads the week sentence with its kind and first day (§0b AC 39)`() {
        val first = LocalDate(2026, 11, 23)
        val injured = CalendarSpan(70, SpanKind.INJURED, first, first.plusDays(10), "Calf strain", null)
        val sick = injured.copy(kind = SpanKind.SICK, first = first.plusDays(2))

        assertEquals(
            "Injured since Mon 23 Nov. 1 of 4 planned runs done.",
            WeekProgress(1, 4, 1, 0, 0.0, injured).sentence(Units.MILES),
        )
        assertEquals("Sick since Wed 25 Nov. No runs yet this week.", WeekProgress(0, 0, 0, 0, 0.0, sick).sentence(Units.MILES))
        val plan = context(emptyList()).copy(activeSpan = injured)
        assertEquals(injured, DashboardState(today = today, plan = plan).weekProgress.activeSpan)
    }

    @Test
    fun `QA-17 a load error is plain words with its status, and the suggestions summary never says nothing to change after one`() {
        val api = { status: Int? -> IntervalsApiException("GET", "/athlete/i1/activities", status, "GET failed after 5 attempts") }
        assertEquals("intervals.icu had a problem answering (HTTP 500). Refresh to try again.", loadErrorText(api(500)))
        assertEquals("intervals.icu could not be reached. Check your connection, then refresh to try again.", loadErrorText(api(null)))
        assertEquals("intervals.icu refused the API key (HTTP 401). Check it in Settings, then refresh.", loadErrorText(api(401)))
        assertTrue(listOf(404, 429, 503).none { "attempts" in loadErrorText(api(it)) || "/athlete" in loadErrorText(api(it)) })

        assertEquals("The plan couldn't be analysed. Refresh to try again.", emptySummaryText(SuggestionsState(error = "x")))
        // Batch A COR-4: an applied plan's estimated paces are not changed by a tick, so the Dashboard never says they are.
        assertFalse("tick" in APPLIED_ESTIMATED_PACES_TEXT, APPLIED_ESTIMATED_PACES_TEXT)
        assertEquals("Not analysed yet.", emptySummaryText(SuggestionsState()))
    }

    @Test
    fun `today's card tells a missing plan from an unreadable one`() {
        val loaded = DashboardState(today = today)

        assertEquals(TodayView.UNAVAILABLE, loaded.copy(planUnavailable = true).todayView)
        // QA-17: with no plan applied, an unreadable calendar is still no plan, not "the plan's details".
        assertEquals(TodayView.NO_PLAN, loaded.copy(planUnavailable = true, noPlanApplied = true).todayView)
        assertEquals(TodayView.LOADING, loaded.copy(loading = true).todayView)
        assertEquals(TodayView.NOTHING, loaded.todayView)
        assertEquals(TodayView.NO_PLAN, loaded.copy(plan = context(emptyList(), planId = null)).todayView)
        assertEquals(TodayView.REST, loaded.copy(plan = context(emptyList())).todayView)
        val workout = entry(today, EntryState.PLANNED, 8000.0)
        assertEquals(TodayView.WORKOUTS, loaded.copy(plan = context(listOf(workout), planId = null)).todayView)
    }

    @Test
    fun `the volume chart ends this week with its planned target and adds only planned weeks with distance`() {
        val plan =
            context(listOf(entry(today, EntryState.PLANNED, 16093.44))).copy(
                plannedWeeks =
                    listOf(
                        monday.plusWeeks(1) to 32186.88,
                        monday.plusWeeks(2) to 0.0,
                    ),
            )
        val state =
            DashboardState(
                today = today,
                weeks = listOf(WeekVolume(monday.minusWeeks(1), 40233.6, 0, 4), WeekVolume(monday, 8046.72, 0, 1)),
                plan = plan,
            )

        val chart = state.volumeChart(Units.MILES)

        assertEquals(listOf(BarKind.PAST, BarKind.NOW, BarKind.PLANNED), chart.bars.map { it.kind })
        assertEquals(listOf("25", "5", "20"), chart.bars.map { it.label })
        assertEquals(10.0, chart.bars[1].target!!, 1e-9)
        assertEquals(1, chart.weeksAhead)
        assertEquals(monday.minusWeeks(1), chart.first)
        assertEquals(monday.plusWeeks(1).plusDays(6), chart.last)
        assertEquals(25.0 * 1609.344, state.previousWeeksAverageM!!, 1e-6)
    }

    @Test
    fun `the switcher line reads this week's progress in one of its forms (SPEC AC 101)`() {
        assertEquals("3 of 5 runs this week", WeekProgress(3, 5, 3, 0, 0.0).switcherSubtitle())
        assertEquals("Missed 2 of 4 · 1 done", WeekProgress(1, 4, 1, 2, 0.0).switcherSubtitle())
        assertEquals("On track · 4 of 4", WeekProgress(4, 4, 4, 0, 0.0).switcherSubtitle())
        assertEquals("No plan applied", (null as WeekProgress?).switcherSubtitle())
        assertEquals("No runs planned this week", WeekProgress(0, 0, 0, 0, 0.0).switcherSubtitle())
        assertEquals("You · On track · 4 of 4", switcherLine(true, AthleteSummary("On track · 4 of 4", false)))
        // QA-29: the switcher button never gives a coached athlete a count that reads as theirs.
        assertEquals("Coached by you", athleteSubtitle(false, 2))
        assertEquals("You · coaching 1", athleteSubtitle(true, 2))
        assertEquals("You", athleteSubtitle(true, 1))
        assertEquals("Coached", switcherLine(false, null))
    }

    @Test
    fun `an athlete is flagged for a missed run or a pending writable suggestion, the trigger for another's flag (SPEC AC 102)`() {
        val onTrack = WeekProgress(4, 4, 4, 0, 0.0)

        assertTrue(attentionFlag(WeekProgress(1, 4, 1, 1, 0.0), pendingWritable = 0))
        assertTrue(attentionFlag(onTrack, pendingWritable = 2))
        assertTrue(attentionFlag(null, pendingWritable = 1))
        assertFalse(attentionFlag(onTrack, pendingWritable = 0))
        assertFalse(attentionFlag(null, pendingWritable = 0))
        val summaries = mapOf("a" to AthleteSummary("x", flagged = true), "b" to AthleteSummary("y", flagged = false))
        assertTrue(othersFlagged(summaries, selected = "b"))
        assertFalse(othersFlagged(summaries, selected = "a"))
    }

    @Test
    fun `a coached athlete's switcher line is this week's subtitle alone, the owner's You before it (SPEC AC 101)`() {
        assertEquals("Missed 1 of 2 · 0 done", switcherLine(false, AthleteSummary("Missed 1 of 2 · 0 done", true)))
        assertEquals("You", switcherLine(true, null))
    }

    @Test
    fun `an athlete's summary colours a missed run and flags it or a pending writable suggestion (SPEC AC 101, 102)`() {
        val missed = WeekProgress(1, 4, 1, 1, 0.0)

        assertEquals(AthleteSummary("Missed 1 of 4 · 1 done", flagged = true, missedRuns = true), athleteSummary(missed, 0))
        assertEquals(AthleteSummary("No plan applied", flagged = true, missedRuns = false), athleteSummary(null, 2))
        assertEquals(
            AthleteSummary("On track · 4 of 4", flagged = false, missedRuns = false),
            athleteSummary(WeekProgress(4, 4, 4, 0, 0.0), 0),
        )
    }

    @Test
    fun `a plan asked to start mid-week has a lead-in week, then full weeks numbered from 1 out of the full weeks`() {
        val monday = LocalDate(2026, 11, 30)
        val thursday = monday.plusDays(3)
        // Lead-in week then 11 full weeks: the last workout falls in week index 11.
        val lastDay = 11 * 7 + 6

        assertEquals("lead-in week", planWeek(monday, lastDay, monday.plusDays(1), thursday))
        assertEquals("lead-in week", planWeek(monday, lastDay, monday.plusDays(6), thursday))
        assertEquals("week 1 of 11", planWeek(monday, lastDay, monday.plusDays(7), thursday))
        assertEquals("week 11 of 11", planWeek(monday, lastDay, monday.plusDays(lastDay.toLong()), thursday))
        assertNull(planWeek(monday, lastDay, monday.plusDays(lastDay + 1L), thursday))
        // Asked to start on the Monday itself, or with no record: no lead-in.
        assertEquals("week 1 of 12", planWeek(monday, lastDay, monday.plusDays(1), monday))
        assertEquals("week 2 of 12", planWeek(monday, lastDay, monday.plusDays(7), null))
    }

    private fun mi(
        miles: Double,
        label: String,
        pace: PaceBand? = EASY,
    ) = LeafStep(label, null, miles * METERS_PER_MILE, DistanceUnit.MI, pace, StepIntensity.ACTIVE)

    private val tempo =
        WorkoutDoc(
            listOf(
                mi(2.0, "warm up"),
                RepeatBlock(
                    2,
                    listOf(
                        LeafStep("T", 900, null, null, PaceBand(425.0, 435.0), StepIntensity.INTERVAL),
                        LeafStep("jog", 180, null, null, null, StepIntensity.REST),
                    ),
                ),
                mi(1.5, "cool down"),
            ),
        )

    @Test
    fun `today's card sums the steps up on one line and states the main set's pace in its zone (SPEC AC 104)`() {
        val rows = stepRows(tempo, Units.MILES)

        assertEquals("2 mi warm up · 2 × 15 min T, 3 min jog · 1.5 mi cool down", oneLine(rows))
        val main = mainSet(rows, Zone.T)
        assertEquals(Zone.T, main?.zone)
        assertEquals("7:05–7:15 /mi", main?.pace)
        assertEquals("8:50–9:40 /mi", mainSet(rows, Zone.E)?.pace)
        assertNull(oneLine(stepRows(null, Units.MILES)))
    }

    @Test
    fun `today's card picks the main set by the workout zone rule, a mixed T and I repeat by its work step (SPEC AC 104)`() {
        val mixed =
            WorkoutDoc(
                listOf(
                    mi(2.0, "warm up"),
                    RepeatBlock(
                        3,
                        listOf(
                            LeafStep("T", 300, null, null, PaceBand(425.0, 435.0), StepIntensity.INTERVAL),
                            LeafStep("I", 60, null, null, PaceBand(390.0, 400.0), StepIntensity.INTERVAL),
                        ),
                    ),
                ),
            )

        assertEquals("7:05–7:15 /mi", mainSet(stepRows(tempo, Units.MILES), tempo, Units.MILES)?.pace)
        val main = mainSet(stepRows(mixed, Units.MILES), mixed, Units.MILES)
        assertEquals(WorkoutClassifier.mainZone(mixed.steps), main?.zone)
        assertEquals(Zone.I, main?.zone)
        assertEquals("3 × 5 min T, 1 min I", main?.label)
        assertEquals("6:30–6:40 /mi", main?.pace)
        // An easy run's main set is its easy step.
        val easy = WorkoutDoc(listOf(mi(5.0, "easy")))
        assertEquals("8:50–9:40 /mi", mainSet(stepRows(easy, Units.MILES), easy, Units.MILES)?.pace)
    }

    @Test
    fun `the hint after today's workout says Tomorrow when the next one is tomorrow (SPEC AC 104)`() {
        val tomorrow = entry(today.plusDays(1), EntryState.PLANNED).copy(title = "2 × 15 min T")

        assertEquals("Tomorrow: 2 × 15 min T", upNext(today, tomorrow))
        assertEquals("Next: Sat 6 · Long run", upNext(today, tomorrow.copy(date = today.plusDays(3), title = "Long run")))
    }

    @Test
    fun `the chart carries the effective ceiling in the display unit, and none without one (SPEC AC 105)`() {
        val state = DashboardState(today = today, weeks = listOf(WeekVolume(monday, 8046.72, 0, 1)))

        assertNull(state.volumeChart(Units.MILES).ceiling)
        assertEquals(40.0, state.copy(ceilingM = 40 * METERS_PER_MILE).volumeChart(Units.MILES).ceiling!!, 1e-9)
        assertEquals(64.37376, state.copy(ceilingM = 40 * METERS_PER_MILE).volumeChart(Units.KILOMETRES).ceiling!!, 1e-9)
    }

    @Test
    fun `a Daniels plan's paces card shows the VDOT of its T band and all of E, M, T, I and R (SPEC AC 106)`() {
        val zones = Vdot.zones(46.1)
        val card = paceCard(mapOf(Zone.E to EASY, Zone.T to zones.t, Zone.I to zones.i))

        assertEquals(46.1, card.vdot!!, 1e-6)
        assertEquals(listOf(Zone.E, Zone.M, Zone.T, Zone.I, Zone.R), card.rows.map { it.zone })
        // The plan's own bands stay; the missing M and R come from the VDOT.
        assertEquals(EASY, card.rows[0].band)
        assertEquals(zones.m.fastSecPerMi, card.rows[1].band.fastSecPerMi, 1e-6)
        assertEquals(zones.r.slowSecPerMi, card.rows[4].band.slowSecPerMi, 1e-6)
    }

    @Test
    fun `a Singles plan's paces card shows its easy band's VDOT and the sub-T bands, or No anchor without one (SPEC AC 106)`() {
        val bands = SinglesMethod().bands(50.0)
        val card = paceCard(mapOf(Zone.E to bands.e, Zone.SUB_T to bands.subT6!!))

        assertEquals(50.0, card.vdot!!, 1e-6)
        assertEquals(listOf("Easy (E)", "Sub-T 3 min", "Sub-T 6 min", "Sub-T 10 min"), card.rows.map { it.label })
        assertEquals(bands.subT10!!.fastSecPerMi, card.rows[3].band.fastSecPerMi, 1e-6)
        val unanchored = paceCard(mapOf(Zone.SUB_T to bands.subT6))
        assertNull(unanchored.vdot)
        assertEquals(listOf(Zone.SUB_T), unanchored.rows.map { it.zone })
    }

    @Test
    fun `a slow runner's paces card shows their bands, as below Daniels' table they are still paced`() {
        val bands = SinglesMethod().bands(25.0)

        val card = paceCard(mapOf(Zone.E to bands.e, Zone.SUB_T to bands.subT6!!))

        assertEquals(25.0, card.vdot!!, 1e-6)
        assertEquals(listOf("Easy (E)", "Sub-T 3 min", "Sub-T 6 min", "Sub-T 10 min"), card.rows.map { it.label })
    }

    @Test
    fun `a Daniels card reads its VDOT from T over I, falls back to I, and has No anchor with neither (SPEC AC 106)`() {
        val onlyI = paceCard(mapOf(Zone.I to Vdot.zones(50.0).i))
        assertEquals(50.0, onlyI.vdot!!, 1e-6)
        assertEquals(listOf(Zone.E, Zone.M, Zone.T, Zone.I, Zone.R), onlyI.rows.map { it.zone })

        val zones = Vdot.zones(46.1)
        val i55 = Vdot.zones(55.0).i
        val both = paceCard(mapOf(Zone.T to zones.t, Zone.I to i55))
        assertEquals(46.1, both.vdot!!, 1e-6)
        listOf(zones.e, zones.m, zones.t, i55, zones.r).zip(both.rows).forEach { (band, row) ->
            assertEquals(band.fastSecPerMi, row.band.fastSecPerMi, 1e-6, row.label)
            assertEquals(band.slowSecPerMi, row.band.slowSecPerMi, 1e-6, row.label)
        }
        // The plan's own I band is shown as it is, not the VDOT's.
        assertEquals(i55, both.rows[3].band)

        val easyOnly = paceCard(mapOf(Zone.E to EASY))
        assertNull(easyOnly.vdot)
        assertEquals(listOf(PaceRow(Zone.E, "Easy (E)", EASY)), easyOnly.rows)
    }

    @Test
    fun `a Singles card keeps the plan's own sub-T band in place of the VDOT's nearest one (SPEC AC 106)`() {
        val bands = SinglesMethod().bands(50.0)
        // The plan's sub-T steps were repaced 3 s/mi faster than its easy band's VDOT gives for the 6 minute reps.
        val own = PaceBand(bands.subT6!!.fastSecPerMi - 3, bands.subT6!!.slowSecPerMi - 3)

        val card = paceCard(mapOf(Zone.E to bands.e, Zone.SUB_T to own))

        assertEquals(50.0, card.vdot!!, 1e-6)
        assertEquals(listOf("Easy (E)", "Sub-T 3 min", "Sub-T 6 min", "Sub-T 10 min"), card.rows.map { it.label })
        assertEquals(listOf(bands.e, bands.subT3, own, bands.subT10), card.rows.map { it.band })
    }

    @Test
    fun `at 720 dp the wellness tiles fit three to a row, none narrower than 220 dp, and wrap below that (SPEC AC 108)`() {
        val perRow = tilesPerRow(720.dp)

        assertEquals(3, perRow)
        assertTrue((720.dp - Spacing.section * (perRow - 1)) / perRow >= TileMinWidth)
        assertEquals(2, tilesPerRow(615.dp))
        assertEquals(1, tilesPerRow(200.dp))
    }

    @Test
    fun `tiles wrap exactly where one more would fall under 220 dp with the gaps between them (SPEC AC 108)`() {
        // Three tiles and two gaps need 3 × 220 + 2 × 18 = 696 dp; two tiles and a gap need 458 dp.
        assertEquals(18.dp, Spacing.section)
        assertEquals(3, tilesPerRow(696.dp))
        assertEquals(2, tilesPerRow(695.dp))
        assertEquals(2, tilesPerRow(458.dp))
        assertEquals(1, tilesPerRow(457.dp))
    }

    @Test
    fun `below the Medium width the recent runs table drops Time and keeps Avg HR, cells following the columns (DB-8)`() {
        val run =
            RunActivity("a1", today.atTime(7, 0), "Run", 8046.72, 2400, 2460, false, null, averageHeartrate = 150.0)
        val cells = runCells(run, Units.MILES)

        val narrow = recentRunColumns(Breakpoints.Medium - 1.dp)
        assertEquals(listOf("Date", "Run", "Distance", "Pace", "Avg HR"), narrow.map { it.title })
        assertEquals(listOf(cells.date, cells.name, cells.distance, cells.pace, "150 bpm"), narrow.map { it.cell(cells) })
        val wide = recentRunColumns(Breakpoints.Medium)
        // COR-3: the time column, elapsed beside the moving pace, is headed so.
        assertEquals(listOf("Date", "Run", "Distance", "Elapsed", "Pace", "Avg HR"), wide.map { it.title })
        assertEquals(cells.time, wide.single { it.title == "Elapsed" }.cell(cells))
    }

    @Test
    fun `the header names the plan's week, and the stamp how long ago the dashboard loaded (DB-5)`() {
        val start = LocalDate(2026, 11, 30)

        assertEquals("week 2 of 16", planWeek(start, 16 * 7 - 1, LocalDate(2026, 12, 9)))
        assertNull(planWeek(start, 6, LocalDate(2026, 12, 9)))
        assertNull(planWeek(start, 6, start.minusDays(1)))
        val loaded = Instant.parse("2026-12-09T12:00:00Z")
        assertEquals("Updated just now", updatedText(loaded, loaded + 59.seconds))
        assertEquals("Updated 5 min ago", updatedText(loaded, loaded + 300.seconds))
        assertEquals("Updated 2 h ago", updatedText(loaded, loaded + 7300.seconds))
    }

    @Test
    fun `a race plan's phases follow its volume curve to the last highest week, then taper, and a plan without a race is base`() {
        // A down week (20) after the rise stays in Build; the peak is the last of the two 30s.
        val volumes = listOf(20.0, 20.0, 22.0, 24.0, 20.0, 26.0, 28.0, 30.0, 30.0, 24.0, 18.0, 15.0)
        val phases = planPhases(volumes, raceWeek = 11)

        assertEquals(
            listOf(BASE, BASE, BUILD, BUILD, BUILD, BUILD, BUILD, BUILD, PEAK, TAPER, TAPER, TAPER),
            phases,
        )
        assertEquals(List(volumes.size) { BASE }, planPhases(volumes, raceWeek = null))
        // A lead-in week is Base and the first full week's volume is the one a rise is measured from.
        assertEquals(listOf(BASE, BASE, BUILD, PEAK, TAPER), planPhases(listOf(10.0, 20.0, 25.0, 30.0, 12.0), raceWeek = 4, leadIn = 1))
    }

    @Test
    fun `the season strip counts down to the race, marks this week and labels each phase where it starts`() {
        val start = LocalDate(2026, 11, 30)
        val volumes = listOf(20.0, 20.0, 22.0, 24.0, 20.0, 26.0, 28.0, 30.0, 30.0, 24.0, 18.0, 15.0)
        val race = SeasonRace(start.plusWeeks(11).plusDays(6), HALF_MARATHON_M, 6300)
        val today = LocalDate(2026, 12, 9)

        val season = assertNotNull(season("Spring Half", start, volumes, today, race, downWeeks = setOf(4)))

        assertEquals(1, season.current)
        assertEquals("you · wk 2", season.marker)
        assertEquals("Week 2 of 12 · base", season.position)
        assertEquals(74L, season.daysToGo)
        assertEquals("74" to "days", season.countdown)
        assertEquals("Half marathon · goal 1:45:00", race.detail(Units.MILES))
        assertEquals(listOf(true, false), season.weeks.take(2).map { it.past })
        assertTrue(season.weeks[4].down)
        assertTrue(season.weeks.last().race)
        assertEquals(
            listOf(
                PhaseSpan("Base", 0, 1),
                PhaseSpan("Build", 2, 7),
                PhaseSpan("Peak", 8, 8),
                PhaseSpan("Taper", 9, 10),
                PhaseSpan("Race", 11, 11),
            ),
            season.spans,
        )
        assertEquals("Race day" to null, season("P", start, volumes, race.date, race)?.countdown)
        assertEquals("Week 12 of 12 · race week", season("P", start, volumes, race.date, race)?.position)
    }

    @Test
    fun `a season without a race has no countdown, numbers weeks after a lead-in, and says when the plan starts or ended`() {
        val start = LocalDate(2026, 11, 30)
        val volumes = List(8) { 20.0 }
        val today = LocalDate(2026, 12, 9)

        val base = assertNotNull(season("Base block", start, volumes, today))
        assertNull(base.race)
        assertNull(base.countdown)
        assertEquals("7 weeks left", base.weeksLeftText)
        assertEquals(listOf(PhaseSpan("Base", 0, 7)), base.spans)

        val leadIn = assertNotNull(season("Base block", start, volumes, today, leadIn = 1))
        assertEquals("you · wk 1", leadIn.marker)
        assertEquals("Week 1 of 7 · base", leadIn.position)
        assertEquals("you · lead-in", season("Base block", start, volumes, start, leadIn = 1)?.marker)

        assertEquals("Starts Mon 30 Nov", season("Base block", start, volumes, start.minusDays(3))?.position)
        assertEquals("Plan finished", season("Base block", start, volumes, start.plusWeeks(9))?.position)
        // A race already run is no longer counted down to.
        assertNull(season("Base block", start, volumes, today, SeasonRace(start.plusDays(2)))?.race)
        assertNull(season("Empty", start, emptyList(), today))
    }

    /** A classified plan workout of [kind] whose steps run [zones] metres in each zone. */
    private fun classified(
        kind: WorkoutKind,
        zones: Map<Zone, Double>,
    ) = ClassifiedWorkout(
        PlanWorkout(1, 7, 0, "W", null, null),
        today,
        0,
        kind,
        zones,
        emptyMap(),
        0.0,
        false,
        false,
        true,
    )

    @Test
    fun `a paired run's distance splits by its workout's threshold-and-faster share, unpaired runs are not split`() {
        val tempo = classified(WorkoutKind.QUALITY, mapOf(Zone.E to 6000.0, Zone.T to 3000.0, Zone.REST to 1000.0, Zone.STRIDE to 0.0))
        val easy = classified(WorkoutKind.EASY, emptyMap())
        val unknown = classified(WorkoutKind.QUALITY, emptyMap())
        assertEquals(0.3, hardShare(tempo)!!, 1e-9)
        assertEquals(0.0, hardShare(easy))
        assertNull(hardShare(unknown))

        fun run(
            id: String,
            date: LocalDate,
            m: Double,
        ) = RunActivity(id, date.atTime(7, 0), "Run", m, 3000, 3000, false, null)
        val runs =
            listOf(
                run("t", monday, 10000.0),
                run("e", monday.plusDays(2), 8000.0),
                run("x", monday.plusDays(3), 5000.0),
                run("u", monday, 4000.0),
            )
        val workouts = mapOf("t" to tempo, "e" to easy, "u" to unknown)

        val splits = weekSplits(runs) { workouts[it.id] }

        assertEquals(mapOf(monday to WeekSplit(7000.0 + 8000.0, 3000.0)), splits)
    }

    @Test
    fun `bars stack unplanned, easy and harder running once a run is matched, and the easy share needs most of the running`() {
        val weeks = (4 downTo 0).map { WeekVolume(monday.minusWeeks(it.toLong()), 10000.0, 0, 3) }
        val splits = (1..4L).associate { monday.minusWeeks(it) to WeekSplit(8000.0, 2000.0) }
        val state = DashboardState(today = today, weeks = weeks, plan = context(emptyList()).copy(weekSplits = splits))

        val chart = state.volumeChart(Units.KILOMETRES)

        assertTrue(chart.split)
        // This week's runs are not matched yet, so the legend explains the plain part.
        assertTrue(chart.notInPlan)
        assertEquals(
            listOf(0.0, 8.0, 2.0),
            chart.bars
                .first()
                .stack!!
                .map { Math.round(it * 1000) / 1000.0 },
        )
        assertEquals(listOf(10.0, 0.0, 0.0), chart.bars.last().stack)
        assertEquals("80", percent(state.easyShare!!))

        // Under half the last four weeks' running matched: no share. No match at all: plain bars.
        val few = state.copy(plan = state.plan!!.copy(weekSplits = mapOf(monday.minusWeeks(1) to WeekSplit(8000.0, 2000.0))))
        assertNull(few.easyShare)
        val none = state.copy(plan = state.plan!!.copy(weekSplits = emptyMap()))
        assertFalse(none.volumeChart(Units.KILOMETRES).split)
        assertNull(
            none
                .volumeChart(Units.KILOMETRES)
                .bars
                .first()
                .stack,
        )
        assertNull(none.easyShare)
    }

    /** [metric]'s reading of [recent] against a 50 ± 5 range, or with no data. */
    private fun reading(
        metric: WellnessMetric,
        recent: Double?,
    ) = MetricReading(metric, recent, recent?.let { NormalRange(50.0, 45.0, 55.0) })

    @Test
    fun `the readiness card names today's session when ready, which fields are off and which way, and what it needs`() {
        val within = WellnessMetric.entries.map { reading(it, 50.0) }
        val ready = readinessView(Readiness(ReadinessVerdict.READY, within), Zone.T)
        assertEquals("Ready for today's threshold session", ready.title)
        assertEquals("All three are within your normal range.", ready.detail)
        assertEquals("Ready for today's run", readinessTitle(ReadinessVerdict.READY, Zone.E))
        assertEquals("Ready to train", readinessTitle(ReadinessVerdict.READY, null))
        assertEquals("Take it easier today", readinessTitle(ReadinessVerdict.EASIER, Zone.T))
        assertEquals("Not enough wellness data", readinessTitle(ReadinessVerdict.UNKNOWN, null))

        val rhrHigh =
            listOf(reading(WellnessMetric.HRV, 40.0), reading(WellnessMetric.RESTING_HR, 60.0), reading(WellnessMetric.SLEEP, 50.0))
        assertEquals(
            "HRV is below and resting HR is above your normal range.",
            readinessDetail(Readiness(ReadinessVerdict.EASIER, rhrHigh)),
        )
        val better =
            listOf(reading(WellnessMetric.HRV, 60.0), reading(WellnessMetric.RESTING_HR, 50.0), reading(WellnessMetric.SLEEP, null))
        assertEquals(
            "HRV is above your normal range, resting HR within it. No recent sleep data.",
            readinessDetail(Readiness(ReadinessVerdict.READY, better)),
        )
        // Sleep has a week of values but too little history for a normal range: the line says so, not that it has no data.
        val shortHistory = better.dropLast(1) + MetricReading(WellnessMetric.SLEEP, 25500.0, null)
        assertEquals(
            "HRV is above your normal range, resting HR within it. Not enough history for a normal range of sleep.",
            readinessDetail(Readiness(ReadinessVerdict.READY, shortHistory)),
        )
        assertEquals("7h 05m", readinessRow(shortHistory.last()).value)
        assertEquals(
            "Readiness needs 3 of the last 7 days and 14 of the 28 before them, for two of HRV, resting HR and sleep.",
            readinessDetail(Readiness(ReadinessVerdict.UNKNOWN, emptyList())),
        )
    }

    @Test
    fun `a readiness row shows the value as the tiles write it, its band and marker on one scale, and nothing without data`() {
        val row = readinessRow(MetricReading(WellnessMetric.RESTING_HR, 60.0, NormalRange(50.0, 45.0, 55.0)))
        assertEquals("Resting HR", row.title)
        assertEquals("60 bpm", row.value)
        assertTrue(row.worse)
        // The scale runs from 45 − 9 to 60 + 9, so the band is 9/33 to 19/33 and the marker 24/33.
        assertEquals(9f / 33, row.bandStart, 1e-6f)
        assertEquals(19f / 33, row.bandEnd, 1e-6f)
        assertEquals(24f / 33, row.marker!!, 1e-6f)
        val empty = readinessRow(MetricReading(WellnessMetric.SLEEP, null, null))
        assertEquals(MISSING, empty.value)
        assertNull(empty.marker)
    }

    private companion object {
        val EASY = PaceBand(530.0, 580.0)
    }
}
