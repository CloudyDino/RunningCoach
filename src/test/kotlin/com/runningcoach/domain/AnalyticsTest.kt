package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinLocalDateTime
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.DayOfWeek
import java.time.DayOfWeek.FRIDAY
import java.time.DayOfWeek.MONDAY
import java.time.DayOfWeek.SATURDAY
import java.time.DayOfWeek.SUNDAY
import java.time.DayOfWeek.THURSDAY
import java.time.DayOfWeek.TUESDAY
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnalyticsTest {
    private val monday = LocalDate.of(2027, 3, 1)

    private fun activity(
        date: LocalDate,
        distanceM: Double?,
        movingTimeSec: Int = 1800,
        type: String = "Run",
    ) = RunActivity(
        id = "i$date$type$distanceM",
        startDateLocal = date.atTime(7, 0).toKotlinLocalDateTime(),
        type = type,
        distanceM = distanceM,
        movingTimeSec = movingTimeSec,
        elapsedTimeSec = movingTimeSec,
        race = false,
        pairedEventId = null,
    )

    private val runs =
        listOf(
            activity(monday, 8000.0, 2400, "Run"),
            activity(monday.plusDays(3), 5000.0, 1500, "TrailRun"),
            activity(monday.plusDays(6), 3000.0, 900, "VirtualRun"),
            activity(monday.plusDays(7), 10000.0, 3000),
        )

    @Test
    fun `weekly volume sums distance, moving time and run count per Monday week and ignores rides (AC 1)`() {
        val withRide = runs + activity(monday.plusDays(2), 40000.0, 5400, "Ride")

        val weeks = Analytics.weeklyVolumes(withRide, monday.plusDays(2).toKotlinLocalDate(), monday.plusDays(8).toKotlinLocalDate())

        assertEquals(listOf(WeekVolume(monday, 16000.0, 4800, 3), WeekVolume(monday.plusWeeks(1), 10000.0, 3000, 1)), weeks)
    }

    @Test
    fun `null and zero distance activities leave every weekly total unchanged (AC 2)`() {
        val noisy = runs + activity(monday.plusDays(1), null, 600) + activity(monday.plusDays(2), 0.0, 600)

        assertEquals(
            Analytics.weeklyVolumes(runs, monday.toKotlinLocalDate(), monday.plusWeeks(1).toKotlinLocalDate()),
            Analytics.weeklyVolumes(noisy, monday.toKotlinLocalDate(), monday.plusWeeks(1).toKotlinLocalDate()),
        )
    }

    @Test
    fun `the effective ceiling is the override, else the applied plan's stored peak, else its highest week (AC 147)`() {
        // Weeks of 5 and 8 mi.
        val plan =
            RuleFixtures.plan(
                listOf(
                    RuleFixtures.workout(1, 0, listOf(RuleFixtures.easyMi(5.0))),
                    RuleFixtures.workout(2, 7, listOf(RuleFixtures.easyMi(8.0))),
                ),
            )

        assertEquals(1.0, Analytics.effectiveCeiling(1.0, plan, 2.0))
        assertEquals(1.0, Analytics.effectiveCeiling(1.0, null, 2.0))
        assertEquals(2.0, Analytics.effectiveCeiling(null, plan, 2.0))
        // An external plan, or a record written before peaks were stored: the plan's own highest week.
        assertEquals(RuleFixtures.mi(8.0), assertNotNull(Analytics.effectiveCeiling(null, plan, null)), 1e-6)
    }

    @Test
    fun `a plan that is not applied sets no effective ceiling, whatever its record stores (AC 147)`() {
        assertNull(Analytics.effectiveCeiling(null, null, 2.0))
        assertNull(Analytics.effectiveCeiling(null, null, null))
    }

    // A Wednesday whose 4 completed weeks start at `monday`; the last of them, monday + 3 weeks, has no run.
    private val volumeToday = monday.plusWeeks(4).plusDays(2)
    private val lastWeek = monday.plusWeeks(3)
    private val threeRunWeeks = (0L..2L).map { activity(monday.plusWeeks(it), 10000.0, 3000) }

    private fun span(
        kind: SpanKind,
        first: LocalDate,
        last: LocalDate,
        availability: Availability = Availability.UNAVAILABLE,
    ) = CalendarSpan(1, kind, first, last, kind.name, null, availability)

    @Test
    fun `current volume leaves out a zero week overlapping a sick span or an open injury report (AC 40)`() {
        val sick = listOf(span(SpanKind.SICK, lastWeek.minusDays(2), lastWeek))
        val openReport = listOf(InjuryReport(lastWeek.plusDays(4), "calf", null))
        val holidayOnRunWeek = listOf(span(SpanKind.HOLIDAY, monday, monday.plusDays(1)))

        assertEquals(
            10000.0,
            Analytics.currentVolume(threeRunWeeks, volumeToday.toKotlinLocalDate(), VolumeUnit.DISTANCE_M, sick, emptyList()),
        )
        assertEquals(
            3000.0,
            Analytics.currentVolume(threeRunWeeks, volumeToday.toKotlinLocalDate(), VolumeUnit.TIME_SEC, emptyList(), openReport),
        )
        // An UNAVAILABLE holiday leaves its run week out too (AC 15), so the three other weeks remain.
        assertEquals(
            20000.0 / 3,
            assertNotNull(
                Analytics.currentVolume(
                    threeRunWeeks,
                    volumeToday.toKotlinLocalDate(),
                    VolumeUnit.DISTANCE_M,
                    holidayOnRunWeek,
                    emptyList(),
                ),
            ),
            1e-9,
        )
    }

    @Test
    fun `current volume keeps a zero week under a NORMAL span and leaves out any week under a LIMITED or UNAVAILABLE one (AC 15)`() {
        // 20, 22, 0 and 24 mi.
        val history = mapOf(0L to 20.0, 1L to 22.0, 3L to 24.0).map { (week, mi) -> activity(monday.plusWeeks(week), mi * METERS_PER_MILE) }
        val zeroWeek = monday.plusWeeks(2)

        fun current(spans: List<CalendarSpan>) =
            assertNotNull(Analytics.currentVolume(history, volumeToday.toKotlinLocalDate(), VolumeUnit.DISTANCE_M, spans, emptyList())) /
                METERS_PER_MILE

        assertEquals(16.5, current(listOf(span(SpanKind.HOLIDAY, zeroWeek, zeroWeek.plusDays(2), Availability.NORMAL))), 1e-9)
        assertEquals(22.0, current(listOf(span(SpanKind.HOLIDAY, zeroWeek, zeroWeek.plusDays(2), Availability.UNAVAILABLE))), 1e-9)
        // A LIMITED span over the first run week leaves it out, run or not.
        assertEquals(46.0 / 3, current(listOf(span(SpanKind.AWAY, monday.plusDays(3), monday.plusDays(3), Availability.LIMITED))), 1e-9)
        // Only a LIMITED span is narrowed by its sports: a NORMAL one naming no running sport keeps its zero week.
        val rideOnly =
            CalendarSpan(2, SpanKind.HOLIDAY, zeroWeek, zeroWeek, "Ride", null, Availability.NORMAL, canTrainSports = listOf("Ride"))
        assertEquals(16.5, current(listOf(rideOnly)), 1e-9)
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(SpanKind::class)
    fun `current volume leaves out a zero week whose last day an absence span touches (AC 40)`(kind: SpanKind) {
        val touchesSunday = listOf(span(kind, lastWeek.plusDays(6), lastWeek.plusDays(9)))

        assertEquals(
            10000.0,
            Analytics.currentVolume(threeRunWeeks, volumeToday.toKotlinLocalDate(), VolumeUnit.DISTANCE_M, touchesSunday, emptyList()),
        )
    }

    @Test
    fun `current volume leaves out a zero week whose Monday a resolved report reaches (AC 40)`() {
        val resolvedOnMonday = listOf(InjuryReport(lastWeek.minusDays(10), "achilles", lastWeek))

        assertEquals(
            10000.0,
            Analytics.currentVolume(threeRunWeeks, volumeToday.toKotlinLocalDate(), VolumeUnit.DISTANCE_M, emptyList(), resolvedOnMonday),
        )
    }

    @Test
    fun `current volume counts a zero week when the span ends the Sunday before it (AC 41)`() {
        val endsBefore = listOf(span(SpanKind.INJURED, lastWeek.minusDays(5), lastWeek.minusDays(1)))

        // The span lies in the run week before, which it leaves out (AC 15); the zero week still counts.
        assertEquals(
            20000.0 / 3,
            assertNotNull(
                Analytics.currentVolume(threeRunWeeks, volumeToday.toKotlinLocalDate(), VolumeUnit.DISTANCE_M, endsBefore, emptyList()),
            ),
            1e-9,
        )
    }

    @Test
    fun `current volume counts a zero week with no span or a report resolved before it (AC 41)`() {
        val resolvedEarlier = listOf(InjuryReport(monday.minusWeeks(2), "shin", monday.minusDays(1)))

        assertEquals(
            7500.0,
            Analytics.currentVolume(threeRunWeeks, volumeToday.toKotlinLocalDate(), VolumeUnit.DISTANCE_M, emptyList(), emptyList()),
        )
        assertEquals(
            7500.0,
            Analytics.currentVolume(threeRunWeeks, volumeToday.toKotlinLocalDate(), VolumeUnit.DISTANCE_M, emptyList(), resolvedEarlier),
        )
    }

    @Test
    fun `a report or injured span touching any of the last 12 weeks is a recent injury (AC 150)`() {
        val windowStart = monday.minusWeeks(Analytics.RECENT_INJURY_WEEKS)

        assertTrue(
            Analytics.recentInjury(listOf(InjuryReport(monday.minusWeeks(30), "knee", null)), emptyList(), monday.toKotlinLocalDate()),
        )
        assertTrue(
            Analytics.recentInjury(
                listOf(InjuryReport(monday.minusWeeks(20), "knee", windowStart)),
                emptyList(),
                monday.toKotlinLocalDate(),
            ),
        )
        assertTrue(
            Analytics.recentInjury(
                emptyList(),
                listOf(span(SpanKind.INJURED, windowStart.minusDays(9), windowStart)),
                monday.toKotlinLocalDate(),
            ),
        )
        assertTrue(
            Analytics.recentInjury(emptyList(), listOf(span(SpanKind.INJURED, monday, monday.plusDays(4))), monday.toKotlinLocalDate()),
        )
    }

    @Test
    fun `an injury ended before the 12 weeks, a later one, or a sick or holiday span is no recent injury (AC 150)`() {
        val dayBefore = monday.minusWeeks(Analytics.RECENT_INJURY_WEEKS).minusDays(1)

        assertFalse(
            Analytics.recentInjury(
                listOf(InjuryReport(dayBefore.minusDays(5), "knee", dayBefore)),
                emptyList(),
                monday.toKotlinLocalDate(),
            ),
        )
        assertFalse(
            Analytics.recentInjury(
                emptyList(),
                listOf(span(SpanKind.INJURED, dayBefore.minusDays(5), dayBefore)),
                monday.toKotlinLocalDate(),
            ),
        )
        assertFalse(Analytics.recentInjury(listOf(InjuryReport(monday.plusDays(1), "knee", null)), emptyList(), monday.toKotlinLocalDate()))
        assertFalse(
            Analytics.recentInjury(
                emptyList(),
                listOf(span(SpanKind.SICK, monday.minusDays(3), monday), span(SpanKind.HOLIDAY, monday.minusDays(9), monday)),
                monday.toKotlinLocalDate(),
            ),
        )
    }

    @Test
    fun `only a LIMITED or UNAVAILABLE injured span is a recent injury (AC 19)`() {
        fun recent(availability: Availability) =
            Analytics.recentInjury(
                emptyList(),
                listOf(span(SpanKind.INJURED, monday.minusDays(3), monday, availability)),
                monday.toKotlinLocalDate(),
            )

        assertFalse(recent(Availability.NORMAL))
        assertTrue(recent(Availability.LIMITED))
        assertTrue(recent(Availability.UNAVAILABLE))
    }

    @Test
    fun `the volume basis is current, established and longest recent volume, and a recent injury turns regain off (AC 150)`() {
        // 30 km weeks 30 to 28 weeks back, beyond a 26-week read, then the three 10 km weeks and a sick week.
        val older = (28L..30L).map { activity(monday.minusWeeks(it - 4), 30000.0, 9000) }
        val history = older + threeRunWeeks
        val sick = listOf(span(SpanKind.SICK, lastWeek, lastWeek.plusDays(2)))
        val calf = listOf(InjuryReport(monday, "calf", monday.plusDays(10)))

        val healthy = Analytics.volumeBasis(history, volumeToday.toKotlinLocalDate(), VolumeUnit.DISTANCE_M, emptyList(), sick)
        val injured = Analytics.volumeBasis(history, volumeToday.toKotlinLocalDate(), VolumeUnit.DISTANCE_M, calf, sick)

        assertEquals(
            ProgressionBasis(
                10000.0,
                30000.0,
                recentInjury = false,
                recentLongestRun = 10000.0,
                peakWeek = 30000.0,
                recentRuns = threeRunWeeks.map { RunVolume(it.startDateLocal.date, checkNotNull(it.distanceM)) },
            ),
            healthy,
        )
        assertEquals(30000.0, healthy.regainVolume)
        assertTrue(injured.recentInjury)
        assertNull(injured.regainVolume)
    }

    @Test
    fun `current volume is absent without a run in the last 4 completed weeks (AC 42)`() {
        val outside = listOf(activity(monday.minusDays(1), 10000.0), activity(volumeToday.minusDays(1), 10000.0))

        assertNull(Analytics.currentVolume(outside, volumeToday.toKotlinLocalDate(), VolumeUnit.DISTANCE_M, emptyList(), emptyList()))
        assertNull(Analytics.currentVolume(emptyList(), volumeToday.toKotlinLocalDate(), VolumeUnit.TIME_SEC, emptyList(), emptyList()))
    }

    @Test
    fun `established volume is the largest 3-week minimum over the last 52 completed weeks (AC 43)`() {
        val currentWeek = monday.plusWeeks(60)

        fun weekAgo(
            weeks: Long,
            distanceM: Double,
        ) = activity(currentWeek.minusWeeks(weeks), distanceM, (distanceM / 4).toInt())

        val history =
            listOf(30000.0, 32000.0, 31000.0).mapIndexed { i, d -> weekAgo(20L - i, d) } +
                listOf(50000.0, 45000.0, 10000.0).mapIndexed { i, d -> weekAgo(8L - i, d) } +
                (53L..55L).map { weekAgo(it, 90000.0) } +
                activity(currentWeek, 90000.0)

        assertEquals(30000.0, Analytics.establishedVolume(history, currentWeek.plusDays(3).toKotlinLocalDate(), VolumeUnit.DISTANCE_M))
        assertEquals(7500.0, Analytics.establishedVolume(history, currentWeek.plusDays(3).toKotlinLocalDate(), VolumeUnit.TIME_SEC))
        assertNull(Analytics.establishedVolume(listOf(weekAgo(5, 20000.0)), currentWeek.toKotlinLocalDate(), VolumeUnit.DISTANCE_M))
    }

    @Test
    fun `established volume counts the week 52 weeks back but not the week before it (AC 43)`() {
        val currentWeek = monday.plusWeeks(60)
        val run = { weeks: Long, distanceM: Double -> activity(currentWeek.minusWeeks(weeks), distanceM) }
        val oldest = (50L..52L).map { run(it, 24000.0) }
        val spillsOver = (51L..53L).map { run(it, 24000.0) } + run(50, 8000.0)

        assertEquals(24000.0, Analytics.establishedVolume(oldest, currentWeek.toKotlinLocalDate(), VolumeUnit.DISTANCE_M))
        assertEquals(8000.0, Analytics.establishedVolume(spillsOver, currentWeek.toKotlinLocalDate(), VolumeUnit.DISTANCE_M))
    }

    @Test
    fun `established volume ignores a partial current week that would complete a window (AC 43)`() {
        val currentWeek = monday.plusWeeks(60)
        val runs = (0L..2L).map { activity(currentWeek.minusWeeks(it), 20000.0) }

        assertNull(Analytics.establishedVolume(runs, currentWeek.plusDays(3).toKotlinLocalDate(), VolumeUnit.DISTANCE_M))
    }

    @Test
    fun `the biggest week of the past year is the largest completed week of the last 52, runs only, spans or not`() {
        val currentWeek = monday.plusWeeks(60)
        val run = { weeks: Long, distanceM: Double -> activity(currentWeek.minusWeeks(weeks), distanceM, (distanceM / 4).toInt()) }
        val history =
            listOf(run(52, 24000.0), run(53, 90000.0), run(10, 20000.0), run(10, 9000.0), run(3, 12000.0)) +
                activity(currentWeek.minusWeeks(2), 80000.0, 9000, "Ride") +
                activity(currentWeek, 50000.0)
        val sick = listOf(span(SpanKind.SICK, currentWeek.minusWeeks(10), currentWeek.minusWeeks(10).plusDays(6)))

        assertEquals(29000.0, Analytics.peakWeek12(history, currentWeek.plusDays(3).toKotlinLocalDate(), VolumeUnit.DISTANCE_M))
        assertEquals(7250.0, Analytics.peakWeek12(history, currentWeek.plusDays(3).toKotlinLocalDate(), VolumeUnit.TIME_SEC))
        assertEquals(
            29000.0,
            Analytics.volumeBasis(history, currentWeek.plusDays(3).toKotlinLocalDate(), VolumeUnit.DISTANCE_M, emptyList(), sick).peakWeek,
        )
        assertNull(
            Analytics.peakWeek12(
                listOf(run(53, 90000.0), activity(currentWeek, 50000.0)),
                currentWeek.toKotlinLocalDate(),
                VolumeUnit.DISTANCE_M,
            ),
        )
    }

    @Test
    fun `recent longest run is the longest counted run of the last 4 completed weeks`() {
        val history =
            threeRunWeeks +
                activity(monday.plusDays(2), 16000.0, 2900) +
                activity(lastWeek, 50000.0, 9000, "Ride") +
                activity(volumeToday, 30000.0, 9000) +
                activity(monday.minusDays(1), 40000.0, 12000)

        assertEquals(16000.0, Analytics.recentLongestRun(history, volumeToday.toKotlinLocalDate(), VolumeUnit.DISTANCE_M))
        assertEquals(3000.0, Analytics.recentLongestRun(history, volumeToday.toKotlinLocalDate(), VolumeUnit.TIME_SEC))
        assertNull(Analytics.recentLongestRun(emptyList(), volumeToday.toKotlinLocalDate(), VolumeUnit.DISTANCE_M))
    }

    @Test
    fun `readiness reads the longest counted run of the last 8 completed weeks and the weeks holding a run (AC 153)`() {
        // Today's week starts 8 weeks after [monday], so the window is weeks 0..7; week 5 holds no run.
        val today = monday.plusWeeks(Analytics.READINESS_LONGEST_RUN_WEEKS).plusDays(2)
        val history =
            (0L..7L).filter { it != 5L }.map { activity(monday.plusWeeks(it), 8000.0 + it, 2400) } +
                activity(monday.plusDays(1), 20000.0, 6000) +
                activity(monday.plusWeeks(6), 30000.0, 9000, "Ride") +
                activity(monday.minusDays(1), 40000.0, 12000) +
                activity(today, 50000.0, 15000)

        assertEquals(
            20000.0,
            Analytics.longestRun(history, today.toKotlinLocalDate(), Analytics.READINESS_LONGEST_RUN_WEEKS, VolumeUnit.DISTANCE_M),
        )
        assertEquals(
            6000.0,
            Analytics.longestRun(history, today.toKotlinLocalDate(), Analytics.READINESS_LONGEST_RUN_WEEKS, VolumeUnit.TIME_SEC),
        )
        // The per-run guard's 4 weeks are unchanged: week 1's 20 km run is outside them.
        assertEquals(8007.0, Analytics.recentLongestRun(history, today.toKotlinLocalDate(), VolumeUnit.DISTANCE_M))
        assertEquals(7, Analytics.weeksWithRuns(history, today.toKotlinLocalDate(), Analytics.READINESS_LONGEST_RUN_WEEKS))
        assertEquals(3, Analytics.weeksWithRuns(history, today.toKotlinLocalDate(), 4L))
        assertEquals(0, Analytics.weeksWithRuns(emptyList(), today.toKotlinLocalDate(), 26L))
    }

    // A Wednesday whose week starts 8 weeks after [monday], so the pattern window is weeks 0..7 from [monday].
    private val patternToday = monday.plusWeeks(Analytics.RUN_PATTERN_WEEKS).plusDays(2)

    /** A run of [km] on [day] of week [week] from [monday]. */
    private fun run(
        week: Long,
        day: DayOfWeek,
        km: Double,
    ) = activity(monday.plusWeeks(week).plusDays(day.ordinal.toLong()), km * 1000)

    /** In each of [weeks], a run of the given km on each weekday of [days]. */
    private fun weeksOf(
        weeks: LongRange,
        days: Map<DayOfWeek, Double>,
    ) = weeks.flatMap { week -> days.map { (day, km) -> run(week, day, km) } }

    private val fourRuns = mapOf(TUESDAY to 6.0, THURSDAY to 8.0, SATURDAY to 5.0, SUNDAY to 16.0)

    @Test
    fun `a steady four runs a week gives four runs on those weekdays with the long run on Sunday`() {
        // A second run the same day counts once; a one-off Monday (1 week in 8) and runs outside the window do not count.
        val history =
            weeksOf(0L..7L, fourRuns) + run(3, TUESDAY, 3.0) + run(5, MONDAY, 4.0) +
                run(-1, MONDAY, 5.0) + run(-1, FRIDAY, 5.0) + run(8, MONDAY, 30.0) + activity(monday, 40000.0, type = "Ride")

        assertEquals(
            pattern(4, setOf(TUESDAY, THURSDAY, SATURDAY, SUNDAY), SUNDAY),
            Analytics.recentRunPattern(history, patternToday.toKotlinLocalDate(), emptyList()),
        )
    }

    @Test
    fun `fewer than three weeks with runs give no pattern`() {
        assertNull(Analytics.recentRunPattern(weeksOf(5L..6L, fourRuns), patternToday.toKotlinLocalDate(), emptyList()))
        assertNull(Analytics.recentRunPattern(emptyList(), patternToday.toKotlinLocalDate(), emptyList()))
        assertNotNull(Analytics.recentRunPattern(weeksOf(5L..7L, fourRuns), patternToday.toKotlinLocalDate(), emptyList()))
    }

    @Test
    fun `weeks touching a sick, injured or holiday span are left out`() {
        // Six runs a week in weeks 0-4, under spans; four a week after.
        val busy = mapOf(MONDAY to 5.0, TUESDAY to 5.0, THURSDAY to 5.0, FRIDAY to 5.0, SATURDAY to 20.0, SUNDAY to 5.0)
        val history = weeksOf(0L..4L, busy) + weeksOf(5L..7L, fourRuns)
        val spans =
            listOf(
                span(SpanKind.HOLIDAY, monday.minusDays(2), monday.plusDays(1)),
                span(SpanKind.SICK, monday.plusWeeks(1), monday.plusWeeks(2)),
                span(SpanKind.INJURED, monday.plusWeeks(3).plusDays(6), monday.plusWeeks(4)),
            )

        assertEquals(
            pattern(4, setOf(TUESDAY, THURSDAY, SATURDAY, SUNDAY), SUNDAY),
            Analytics.recentRunPattern(history, patternToday.toKotlinLocalDate(), spans),
        )
        assertEquals(6, Analytics.recentRunPattern(history, patternToday.toKotlinLocalDate(), emptyList())?.runsPerWeek)
        assertNull(
            Analytics.recentRunPattern(
                history,
                patternToday.toKotlinLocalDate(),
                spans + span(SpanKind.SICK, patternToday.minusWeeks(2), patternToday),
            ),
        )
    }

    @Test
    fun `weeks touching only NORMAL spans count toward the pattern, LIMITED ones are left out (AC 16)`() {
        val busy = mapOf(MONDAY to 5.0, TUESDAY to 5.0, THURSDAY to 5.0, FRIDAY to 5.0, SATURDAY to 20.0, SUNDAY to 5.0)
        val history = weeksOf(0L..4L, busy) + weeksOf(5L..7L, fourRuns)

        fun spans(availability: Availability) = listOf(span(SpanKind.HOLIDAY, monday, monday.plusWeeks(4).plusDays(6), availability))

        assertEquals(6, Analytics.recentRunPattern(history, patternToday.toKotlinLocalDate(), spans(Availability.NORMAL))?.runsPerWeek)
        assertEquals(
            pattern(4, setOf(TUESDAY, THURSDAY, SATURDAY, SUNDAY), SUNDAY),
            Analytics.recentRunPattern(history, patternToday.toKotlinLocalDate(), spans(Availability.LIMITED)),
        )
    }

    @Test
    fun `runs per week is the median rounded half-up, at least three, with the run days topped up by the most-run others`() {
        // Two runs a week, plus Friday in 1 of 8 weeks (under the 25% share) and Monday in none.
        val twice = weeksOf(0L..7L, mapOf(TUESDAY to 6.0, SUNDAY to 12.0)) + run(2, FRIDAY, 5.0)
        assertEquals(
            pattern(3, setOf(TUESDAY, FRIDAY, SUNDAY), SUNDAY),
            Analytics.recentRunPattern(twice, patternToday.toKotlinLocalDate(), emptyList()),
        )

        // Weeks of 4, 4, 5 and 5 runs: a median of 4.5 rounds up to 5.
        val mixed = weeksOf(0L..3L, fourRuns) + run(2, MONDAY, 5.0) + run(3, MONDAY, 5.0)
        assertEquals(5, Analytics.recentRunPattern(mixed, patternToday.toKotlinLocalDate(), emptyList())?.runsPerWeek)
    }

    @Test
    fun `the long-run day is the weekday most often holding the week's longest run, the latest of equal ones`() {
        val saturdayFirst =
            weeksOf(0L..1L, mapOf(TUESDAY to 6.0, SATURDAY to 16.0, SUNDAY to 5.0)) +
                weeksOf(2L..3L, mapOf(TUESDAY to 6.0, SATURDAY to 5.0, SUNDAY to 16.0))
        assertEquals(
            kotlinx.datetime.DayOfWeek.SUNDAY,
            Analytics.recentRunPattern(saturdayFirst, patternToday.toKotlinLocalDate(), emptyList())?.longRunDay,
        )

        val sundayFirst =
            weeksOf(0L..1L, mapOf(TUESDAY to 6.0, SATURDAY to 5.0, SUNDAY to 16.0)) +
                weeksOf(2L..3L, mapOf(TUESDAY to 6.0, SATURDAY to 16.0, SUNDAY to 5.0))
        assertEquals(
            kotlinx.datetime.DayOfWeek.SATURDAY,
            Analytics.recentRunPattern(sundayFirst, patternToday.toKotlinLocalDate(), emptyList())?.longRunDay,
        )

        // Equal longest runs in a week go to the later day.
        val even = weeksOf(0L..3L, mapOf(TUESDAY to 6.0, SATURDAY to 12.0, SUNDAY to 12.0))
        assertEquals(
            kotlinx.datetime.DayOfWeek.SUNDAY,
            Analytics.recentRunPattern(even, patternToday.toKotlinLocalDate(), emptyList())?.longRunDay,
        )
    }

    @Test
    fun `the long-run day is a run day even when run on in under a quarter of the weeks`() {
        // Five weeks, each long run on a different weekday; Tuesday and Thursday are run every week.
        val longDays = listOf(MONDAY, FRIDAY, SATURDAY, SUNDAY, DayOfWeek.WEDNESDAY)
        val history =
            (0L..4L).flatMap { week -> listOf(run(week, TUESDAY, 5.0), run(week, THURSDAY, 5.0), run(week, longDays[week.toInt()], 15.0)) }

        val pattern = assertNotNull(Analytics.recentRunPattern(history, patternToday.toKotlinLocalDate(), emptyList()))

        assertEquals(kotlinx.datetime.DayOfWeek.WEDNESDAY, pattern.longRunDay)
        assertTrue(pattern.longRunDay in pattern.runDays)
        assertEquals(3, pattern.runsPerWeek)
    }

    private fun pattern(
        runs: Int,
        days: Set<DayOfWeek>,
        longRunDay: DayOfWeek,
    ): RunPattern =
        RunPattern(
            runs,
            days.map { kotlinx.datetime.DayOfWeek.valueOf(it.name) }.toSet(),
            kotlinx.datetime.DayOfWeek.valueOf(longRunDay.name),
        )
}
