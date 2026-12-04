package com.runningcoach.domain

import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Race readiness (SPEC AC 153–160, 165), called directly with plain values. */
class RaceReadinessTest {
    private fun miles(value: Double) = value * METERS_PER_MILE

    private fun signals(
        weeklyMiles: Double?,
        longestMiles: Double?,
        runs: Int?,
        hours: Double? = null,
        weeksWithRuns: Int = RaceReadiness.HISTORY_WEEKS,
    ) = ReadinessSignals(weeklyMiles?.let(::miles), longestMiles?.let(::miles), runs, hours?.times(HOUR_SEC), weeksWithRuns)

    @Test
    fun `Daniels suggests the longest distance whose thresholds pass, else a 5K (AC 156)`() {
        val fixtures =
            listOf(
                signals(15.0, 6.0, 4) to FIVE_K_M,
                signals(26.0, 8.0, 4) to TEN_K_M,
                signals(28.0, 9.5, 5) to HALF_MARATHON_M,
                signals(40.0, 13.0, 5) to MARATHON_M,
                signals(40.0, 13.0, 3) to HALF_MARATHON_M,
                signals(40.0, 7.0, 5) to FIVE_K_M,
            )
        fixtures.forEach { (signals, expected) -> assertEquals(expected, RaceReadiness.suggest(signals, MethodId.DANIELS), "$signals") }
    }

    @Test
    fun `Singles also needs 4 h a week, and 7 h with 26 weeks of history for a marathon (AC 158)`() {
        assertEquals(FIVE_K_M, RaceReadiness.suggest(signals(40.0, 13.0, 5, hours = 3.5), MethodId.SINGLES))
        assertEquals(MARATHON_M, RaceReadiness.suggest(signals(45.0, 14.0, 6, hours = 7.5), MethodId.SINGLES))
        assertEquals(HALF_MARATHON_M, RaceReadiness.suggest(signals(45.0, 14.0, 6, hours = 7.5, weeksWithRuns = 20), MethodId.SINGLES))
    }

    @Test
    fun `no recent running suggests a 5K for either method (AC 157)`() {
        val none = ReadinessSignals(null, null, null, null, 0)
        assertEquals(FIVE_K_M, RaceReadiness.suggest(none, MethodId.DANIELS))
        assertEquals(FIVE_K_M, RaceReadiness.suggest(none, MethodId.SINGLES))
    }

    @Test
    fun `each threshold passes at its value and fails just under it, a missing value failing (AC 154, 155)`() {
        val ready = signals(25.0, 11.0, 4, hours = 7.0)
        val tick = 1e-6
        val daniels = { d: Double, s: ReadinessSignals -> RaceReadiness.failures(d, s, MethodId.DANIELS).map { it.signal } }
        val singles = { d: Double, s: ReadinessSignals -> RaceReadiness.failures(d, s, MethodId.SINGLES).map { it.signal } }

        for (distance in listOf(METERS_PER_MILE, FIVE_K_M, TEN_K_M, FIFTEEN_K_M, HALF_MARATHON_M, MARATHON_M)) {
            assertEquals(emptyList(), daniels(distance, ready), "$distance")
            assertEquals(emptyList(), singles(distance, ready), "$distance")
        }
        assertEquals(emptyList(), daniels(FIVE_K_M, ReadinessSignals(null, null, null, null, 0)), "AC 154 5K: none")
        assertEquals(listOf(ReadinessSignal.WEEKLY_DISTANCE), daniels(TEN_K_M, ready.copy(weeklyDistanceM = miles(25.0) - tick)))
        assertEquals(listOf(ReadinessSignal.LONGEST_RUN), daniels(TEN_K_M, ready.copy(longestRunM = miles(8.0) - tick)))
        assertEquals(emptyList(), daniels(TEN_K_M, ready.copy(longestRunM = miles(8.0))))
        assertEquals(listOf(ReadinessSignal.LONGEST_RUN), daniels(FIFTEEN_K_M, ready.copy(longestRunM = miles(9.0) - tick)))
        assertEquals(listOf(ReadinessSignal.LONGEST_RUN), daniels(HALF_MARATHON_M, ready.copy(longestRunM = miles(9.0) - tick)))
        assertEquals(emptyList(), daniels(HALF_MARATHON_M, ready.copy(longestRunM = miles(9.0), runsPerWeek = 3)))
        assertEquals(listOf(ReadinessSignal.LONGEST_RUN), daniels(MARATHON_M, ready.copy(longestRunM = miles(11.0) - tick)))
        assertEquals(listOf(ReadinessSignal.RUNS_PER_WEEK), daniels(MARATHON_M, ready.copy(runsPerWeek = 3)))
        assertEquals(listOf(ReadinessSignal.RUNS_PER_WEEK), daniels(MARATHON_M, ready.copy(runsPerWeek = null)))
        assertEquals(listOf(ReadinessSignal.WEEKLY_TIME), singles(METERS_PER_MILE, ready.copy(weeklyTimeSec = 14_400.0 - tick)))
        assertEquals(emptyList(), singles(HALF_MARATHON_M, ready.copy(weeklyTimeSec = 14_400.0)))
        assertEquals(listOf(ReadinessSignal.WEEKLY_TIME), singles(MARATHON_M, ready.copy(weeklyTimeSec = 25_200.0 - tick)))
        assertEquals(listOf(ReadinessSignal.HISTORY_WEEKS), singles(MARATHON_M, ready.copy(weeksWithRuns = 25)))
        assertEquals(listOf(ReadinessSignal.WEEKLY_TIME), singles(TEN_K_M, ready.copy(weeklyTimeSec = null)))
        assertEquals(
            listOf(
                ReadinessFailure(ReadinessSignal.WEEKLY_DISTANCE, null, miles(25.0)),
                ReadinessFailure(ReadinessSignal.LONGEST_RUN, null, miles(11.0)),
            ),
            RaceReadiness.failures(MARATHON_M, ready.copy(weeklyDistanceM = null, longestRunM = null), MethodId.DANIELS),
        )
    }

    @Test
    fun `the minimum weeks are 12 for the marathon, 8 for the 10K to the half and 6 for shorter races (AC 159)`() {
        assertEquals(
            listOf(6, 6, 8, 8, 8, 12),
            listOf(METERS_PER_MILE, FIVE_K_M, TEN_K_M, FIFTEEN_K_M, HALF_MARATHON_M, MARATHON_M).map(RaceReadiness::minimumWeeks),
        )
    }

    @Test
    fun `an unready marathon in 12 weeks names each failing signal, the weeks, a 5K and the earliest date (AC 160)`() {
        val note = assertNotNull(note(MARATHON_M, AC_160_SIGNALS, LocalDate.of(2027, 5, 30)))
        val message = note.message(::value, ::threshold, ::raceName)

        assertEquals(12, note.fullWeeks)
        assertEquals(LocalDate.of(2027, 8, 8), note.earliestRaceDate)
        listOf("6.0 mi", "15.0 mi", "25 mi", "11 mi", "12 weeks", "5K", "8 Aug 2027").forEach {
            assertTrue(it in message, "'$it' in '$message'")
        }
        assertEquals(
            "You run 15.0 mi a week and your longest recent run is 6.0 mi; a marathon needs 25 mi a week and a long run of " +
                "11 mi. In 12 weeks that needs a faster build than the books allow. Consider a 5K, or a race on or after 8 Aug 2027.",
            message,
        )
        // F = 21 still shows the note; F = 22, the minimum plus the base weeks, does not.
        assertEquals(21, note(MARATHON_M, AC_160_SIGNALS, LocalDate.of(2027, 8, 1))?.fullWeeks)
        assertNull(note(MARATHON_M, AC_160_SIGNALS, LocalDate.of(2027, 8, 8)))
    }

    @Test
    fun `a ready runner gets a note only when the plan is shorter than the distance's minimum weeks (AC 159)`() {
        val ready = signals(40.0, 13.0, 5)
        // From Monday 8 Mar: Sunday 16 May is in full week 10, Sunday 23 May in week 11, Sunday 30 May in week 12.
        val short = assertNotNull(note(MARATHON_M, ready, LocalDate.of(2027, 5, 23)))

        assertEquals(emptyList(), short.failures)
        assertEquals(LocalDate.of(2027, 5, 30), short.earliestRaceDate)
        // A ready runner short of a marathon's weeks is offered the half, which 11 weeks fit (COR-1 ruling).
        assertEquals(HALF_MARATHON_M, short.suggestedM)
        assertEquals(
            "In 11 weeks a marathon needs a faster build than the books allow. Consider a half marathon, or a race on or " +
                "after 30 May 2027.",
            short.message(::value, ::threshold, ::raceName),
        )
        assertNull(note(MARATHON_M, ready, LocalDate.of(2027, 5, 30)))
        assertNull(note(MARATHON_M, ready, null), "no race date and thresholds pass")
        // A 5K has no Daniels thresholds: a note only under 6 weeks.
        assertNotNull(note(FIVE_K_M, AC_160_SIGNALS, LocalDate.of(2027, 4, 11)))
        assertNull(note(FIVE_K_M, AC_160_SIGNALS, LocalDate.of(2027, 4, 18)))
    }

    @Test
    fun `a ready runner short on weeks is offered only a shorter race the weeks fit, never a longer one (AC 160)`() {
        val ready = signals(40.0, 13.0, 5)
        val distances = listOf(METERS_PER_MILE, FIVE_K_M, TEN_K_M, FIFTEEN_K_M, HALF_MARATHON_M, MARATHON_M)
        // From Monday 8 Mar, Sunday 11 Apr is in full week 5: no distance's minimum weeks fit, so only a later race is offered.
        for (distance in distances) {
            val note = assertNotNull(note(distance, ready, LocalDate.of(2027, 4, 11)), "$distance")
            val message = note.message(::value, ::threshold, ::raceName)

            assertEquals(5, note.fullWeeks)
            assertNull(note.suggestedM, "$distance: $message")
            assertEquals(
                "In 5 weeks a ${raceName(distance)} needs a faster build than the books allow. Consider a race on or after " +
                    "${note.earliestRaceDate?.format(DAY_MONTH_YEAR)}.",
                message,
            )
        }
        // In 7 weeks only the 5K fits (6 weeks; the 10K needs 8): it is offered for the 10K to the marathon.
        val seven = LocalDate.of(2027, 4, 25)
        for (distance in listOf(TEN_K_M, FIFTEEN_K_M, HALF_MARATHON_M, MARATHON_M)) {
            assertEquals(FIVE_K_M, note(distance, ready, seven)?.suggestedM, "$distance")
        }
        assertNull(note(FIVE_K_M, ready, seven), "a 5K fits 7 weeks")
        // In 8 to 11 weeks a marathon is offered the half, the longest shorter race the weeks fit.
        assertEquals(HALF_MARATHON_M, note(MARATHON_M, ready, LocalDate.of(2027, 5, 2))?.suggestedM)
        // A shorter race whose thresholds fail is never offered: with 3 runs a week the half is the longest that passes.
        assertEquals(HALF_MARATHON_M, note(MARATHON_M, signals(40.0, 13.0, 3), LocalDate.of(2027, 5, 2))?.suggestedM)
        assertEquals(TEN_K_M, note(MARATHON_M, signals(26.0, 8.0, 5), LocalDate.of(2027, 5, 2))?.suggestedM)
    }

    @Test
    fun `an unready runner is offered no longer race either, so a Singles mile under 4 h a week gets only a later date (AC 160)`() {
        val underHours = signals(40.0, 13.0, 5, hours = 3.5)
        val note =
            assertNotNull(RaceReadiness.note(METERS_PER_MILE, underHours, MethodId.SINGLES, START, LocalDate.of(2027, 5, 30)))

        assertEquals(listOf(ReadinessSignal.WEEKLY_TIME), note.failures.map { it.signal })
        assertNull(note.suggestedM)
        assertTrue("Consider a race on or after" in note.message(::value, ::threshold, ::raceName))
    }

    @Test
    fun `a lead-in leaves the weeks to the race at full weeks, and no race date leaves the note undated (AC 159, 160)`() {
        // From Wednesday 10 Mar the lead-in is no full week, so Sunday 30 May is 11 full weeks out and 22 end on 15 Aug.
        val leadIn =
            assertNotNull(RaceReadiness.note(MARATHON_M, AC_160_SIGNALS, MethodId.DANIELS, START.plusDays(2), LocalDate.of(2027, 5, 30)))
        assertEquals(11, leadIn.fullWeeks)
        assertEquals(LocalDate.of(2027, 8, 15), leadIn.earliestRaceDate)

        val undated = assertNotNull(note(MARATHON_M, AC_160_SIGNALS, null))
        assertNull(undated.fullWeeks)
        assertNull(undated.earliestRaceDate)
        assertEquals(
            "You run 15.0 mi a week and your longest recent run is 6.0 mi; a marathon needs 25 mi a week and a long run of 11 mi.",
            undated.message(::value, ::threshold, ::raceName),
        )
    }

    private fun note(
        distanceM: Double,
        signals: ReadinessSignals,
        raceDate: LocalDate?,
    ) = RaceReadiness.note(distanceM, signals, MethodId.DANIELS, START, raceDate)

    // Figures the athlete has to one decimal, thresholds whole, as the plan builder shows them in miles.
    private fun value(
        signal: ReadinessSignal,
        v: Double,
    ): String = if (signal in DISTANCES) "${formatOneDecimal(v / METERS_PER_MILE)} mi" else formatDecimal(v)

    private fun threshold(
        signal: ReadinessSignal,
        v: Double,
    ): String = if (signal in DISTANCES) "${Math.round(v / METERS_PER_MILE)} mi" else formatDecimal(v)

    private fun raceName(distanceM: Double): String =
        mapOf(
            METERS_PER_MILE to "mile",
            FIVE_K_M to "5K",
            FIFTEEN_K_M to "15K",
            TEN_K_M to "10K",
            HALF_MARATHON_M to "half marathon",
            MARATHON_M to "marathon",
        ).getValue(distanceM)

    companion object {
        private const val HOUR_SEC = 3600.0
        private val DISTANCES = setOf(ReadinessSignal.WEEKLY_DISTANCE, ReadinessSignal.LONGEST_RUN)
        private val START: LocalDate = LocalDate.of(2027, 3, 8)
        private val AC_160_SIGNALS = ReadinessSignals(15 * METERS_PER_MILE, 6 * METERS_PER_MILE, 4, null, 26)
    }
}
