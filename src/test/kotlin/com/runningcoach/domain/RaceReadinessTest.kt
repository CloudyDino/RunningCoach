package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Race readiness, its completion and performance tiers (SPEC AC 153–160, 165), called directly with plain values. */
class RaceReadinessTest {
    private fun miles(value: Double) = value * METERS_PER_MILE

    @Test
    fun `shared date presentation matches desktop for each month and extended years`() {
        for (year in listOf(-10000, -1, 0, 1, 999, 2027, 9999, 10000)) {
            for (month in 1..12) {
                for (day in listOf(1, 20)) {
                    val date = LocalDate.of(year, month, day)
                    assertEquals(date.format(DAY_MONTH_YEAR), formatEnglishDate(date.toKotlinLocalDate()))
                    assertEquals(formatDisplayDate(date), formatEnglishWeekdayDate(date.toKotlinLocalDate()))
                }
            }
        }
    }

    private fun signals(
        weeklyMiles: Double?,
        longestMiles: Double?,
        runs: Int?,
        hours: Double? = null,
        weeksWithRuns: Int = RaceReadiness.HISTORY_WEEKS,
    ) = ReadinessSignals(weeklyMiles?.let(::miles), longestMiles?.let(::miles), runs, hours?.times(HOUR_SEC), weeksWithRuns)

    @Test
    fun `the suggestion is the longest distance whose performance tier the athlete meets, else whose finishing plan fits 12 weeks`() {
        val fixtures =
            listOf(
                // Pfitzinger's tier met: 25 mi and long runs of 8, 9 and 11 mi, the marathon with 4 runs a week.
                signals(40.0, 13.0, 5) to MARATHON_M,
                signals(44.0, 20.0, 5) to MARATHON_M,
                signals(40.0, 13.0, 3) to HALF_MARATHON_M,
                signals(29.0, 9.0, 5) to HALF_MARATHON_M,
                // The half's finishing plan would take 10 weeks, but the 10K's tier is met and the half's is not.
                signals(26.0, 8.0, 4) to TEN_K_M,
                // The marathon's finishing plan fits 12 weeks from week 9, but its tier wants an 11 mi long run.
                signals(45.0, 10.0, 5) to HALF_MARATHON_M,
                // Under every tier: joining the half's plan at week 7 leaves 12 weeks, a hair under its volume 13.
                signals(23.0, 7.0, 4) to HALF_MARATHON_M,
                signals(23.0 - TICK_MILES, 7.0, 4) to TEN_K_M,
                signals(16.0, 4.0, 4) to TEN_K_M,
                signals(15.0, 6.0, 4) to FIVE_K_M,
                signals(6.3, 7.1, 3) to FIVE_K_M,
            )
        fixtures.forEach { (signals, expected) -> assertEquals(expected, RaceReadiness.suggest(signals), "$signals") }
    }

    @Test
    fun `Singles' suggestion also needs Copeland's 4 h a week for a tier, and 7 h with 26 weeks of history for the marathon (AC 158)`() {
        // Under 4 h every tier misses: the half's finishing plan, joined at its last week, fits.
        assertEquals(HALF_MARATHON_M, RaceReadiness.suggest(signals(40.0, 13.0, 5, hours = 3.5), MethodId.SINGLES))
        assertEquals(MARATHON_M, RaceReadiness.suggest(signals(40.0, 13.0, 5, hours = 3.5), MethodId.DANIELS), "Daniels reads no hours")
        assertEquals(MARATHON_M, RaceReadiness.suggest(signals(45.0, 14.0, 6, hours = 7.5), MethodId.SINGLES))
        assertEquals(HALF_MARATHON_M, RaceReadiness.suggest(signals(45.0, 14.0, 6, hours = 7.5, weeksWithRuns = 20), MethodId.SINGLES))
        assertEquals(HALF_MARATHON_M, RaceReadiness.suggest(signals(45.0, 14.0, 6, hours = 6.5), MethodId.SINGLES))
        assertEquals(TEN_K_M, RaceReadiness.suggest(signals(26.0, 8.0, 4, hours = 4.0), MethodId.SINGLES))
    }

    @Test
    fun `Singles' completion fallback reads no hours, so under 4 h a week it can still suggest the marathon (AC 158, RR-2)`() {
        // 45 mi with a 10 mi long run on 3.5 h a week meets no Singles tier, but already joins the marathon's finishing
        // plan within its 12 weeks; Daniels meets the half's tier first.
        val signals = signals(45.0, 10.0, 5, hours = 3.5)

        assertEquals(emptyList(), RaceReadiness.failures(HALF_MARATHON_M, signals, MethodId.DANIELS))
        assertTrue(RaceReadiness.failures(TEN_K_M, signals, MethodId.SINGLES).any { it.signal == ReadinessSignal.WEEKLY_TIME })
        assertEquals(MARATHON_M, RaceReadiness.suggest(signals, MethodId.SINGLES))
        assertEquals(HALF_MARATHON_M, RaceReadiness.suggest(signals, MethodId.DANIELS))
    }

    @Test
    fun `no recent running suggests a 5K (AC 157)`() {
        assertEquals(FIVE_K_M, RaceReadiness.suggest(ReadinessSignals(null, null, null, null, 0)))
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
    fun `the join point is the last week whose volume and long run, and every earlier week's, the athlete runs`() {
        // Each distance's (weekly, longest) in miles to the weeks its finishing plan takes, at and just under each boundary.
        val fixtures =
            mapOf(
                FIVE_K_M to
                    listOf(
                        signals(0.0, 0.0, null) to 9,
                        signals(12.0, 4.0, 4) to 9,
                        signals(18.0 - TICK_MILES, 6.0, 4) to 9,
                        signals(18.0, 6.0, 4) to 8,
                        signals(26.0, 6.0, 4) to 1,
                    ),
                TEN_K_M to
                    listOf(
                        signals(16.0, 4.0, 4) to 9,
                        signals(24.0, 7.0 - TICK_MILES, 4) to 9,
                        signals(24.0, 7.0, 4) to 8,
                        signals(29.0, 8.0, 4) to 1,
                    ),
                HALF_MARATHON_M to
                    listOf(
                        signals(7.0 - TICK_MILES, 3.0, 4) to 18,
                        signals(7.0, 3.0, 4) to 18,
                        signals(9.0, 3.0, 4) to 17,
                        signals(28.0, 8.0, 4) to 8,
                        // Week 13's 31 mi follows week 12's 32: joining past week 11 needs the 32.
                        signals(31.0, 10.0, 4) to 8,
                        signals(32.0, 10.0, 4) to 1,
                    ),
                MARATHON_M to
                    listOf(
                        signals(15.0, 3.0, 4) to 18,
                        signals(23.0, 6.0, 4) to 17,
                        signals(45.0, 18.0 - TICK_MILES, 4) to 7,
                        signals(45.0, 18.0, 4) to 5,
                        signals(50.0, 23.0, 4) to 1,
                    ),
            )
        for ((distance, cases) in fixtures) {
            cases.forEach { (signals, weeks) ->
                assertEquals(weeks, RaceReadiness.completionWeeks(distance, signals), "$distance $signals")
            }
        }
        // The mile reads the 5K's plan and the 15K the half's.
        assertEquals(8, RaceReadiness.completionWeeks(METERS_PER_MILE, signals(18.0, 6.0, 4)))
        assertEquals(8, RaceReadiness.completionWeeks(FIFTEEN_K_M, signals(28.0, 8.0, 4)))
    }

    @Test
    fun `the user's 6_3 mi weeks and 7_1 mi long run are in a good spot for a 10K in 11 weeks, told with a goal what racing it takes`() {
        // Without a typed goal the line under the tier waits for one (user feedback 2026-12-05).
        assertEquals(1, lines(note(TEN_K_M, USER_SIGNALS, ELEVEN_WEEKS)).size)
        val note = note(TEN_K_M, USER_SIGNALS, ELEVEN_WEEKS, goalSet = true)

        assertEquals(11, note.fullWeeks)
        assertEquals(
            listOf(
                ReadinessLine(
                    "You're in a good spot to finish a 10K: from 6.3 mi a week and a longest recent run of 7.1 mi, a " +
                        "beginner's plan takes 9 weeks and you have 11.",
                    true,
                ),
                ReadinessLine(
                    "To race a 10K for time, build your base first: raise your weekly mileage to 25 mi and your long run to 8 mi " +
                        "before focusing on improving this distance.",
                    false,
                ),
            ),
            lines(note),
        )
    }

    @Test
    fun `A both checks pass`() {
        val note = note(HALF_MARATHON_M, READY, ELEVEN_WEEKS, goalSet = true)

        assertEquals(
            listOf(
                ReadinessLine(
                    // Past the finishing plan's peak, its weeks are behind the athlete (QA-10).
                    "You're in a good spot to finish a half marathon: from 40.0 mi a week and a longest recent run of 13.0 mi, " +
                        "you already have the base a beginner's plan builds.",
                    true,
                ),
                ReadinessLine("You're ready to train to improve your half marathon time.", true),
            ),
            lines(note),
        )
    }

    @Test
    fun `B completion passes but the base is short of the performance tier`() {
        val note = note(HALF_MARATHON_M, signals(20.0, 9.0, 4), LocalDate.of(2027, 6, 20), goalSet = true)

        assertEquals(15, note.fullWeeks)
        assertEquals(13, note.completion.weeksNeeded)
        assertNull(note.completion.instead)
        assertEquals(listOf(ReadinessSignal.WEEKLY_DISTANCE), note.performance?.failures?.map { it.signal })
        assertEquals(
            "To race a half marathon for time, build your base first: raise your weekly mileage to 25 mi before focusing on " +
                "improving this distance.",
            lines(note).last().text,
        )
    }

    @Test
    fun `C completion falls short, offering a shorter race or the earliest date, and with no goal shows no performance line`() {
        val note = note(HALF_MARATHON_M, USER_SIGNALS, ELEVEN_WEEKS)

        assertEquals(CompletionCheck(18, RaceAlternative(TEN_K_M, LocalDate.of(2027, 7, 11).toKotlinLocalDate())), note.completion)
        assertNull(note.performance)
        assertEquals(
            listOf(
                ReadinessLine(
                    "Not yet in a good spot to finish a half marathon: from 6.3 mi a week and a longest recent run of 7.1 mi, " +
                        "a beginner's plan takes 18 weeks and you have 11. Focus on finishing: consider a 10K, or a race on or " +
                        "after 11 Jul 2027.",
                    false,
                ),
            ),
            lines(note),
        )
        // The earliest date is the first race on the same weekday whose plan has the 18 weeks; no shorter race fits 5 weeks.
        assertEquals(18, note(HALF_MARATHON_M, USER_SIGNALS, LocalDate.of(2027, 7, 11)).fullWeeks)
        assertNull(note(HALF_MARATHON_M, USER_SIGNALS, LocalDate.of(2027, 7, 11)).completion.instead)
        assertEquals(
            RaceAlternative(null, LocalDate.of(2027, 7, 11).toKotlinLocalDate()),
            note(HALF_MARATHON_M, USER_SIGNALS, LocalDate.of(2027, 4, 11)).completion.instead,
        )
        // A 5K needing 4 weeks in a 3-week plan: the earliest date still gives the shortest plan, 6 weeks.
        val close = note(FIVE_K_M, signals(21.0, 6.0, 4), LocalDate.of(2027, 3, 28))
        assertEquals(CompletionCheck(4, RaceAlternative(null, LocalDate.of(2027, 4, 18).toKotlinLocalDate())), close.completion)
    }

    @Test
    fun `D the base is there but the weeks are short of a performance plan, offering a shorter race or a later date`() {
        // From Monday 8 Mar, Sunday 25 Apr is in full week 7: a 10K needs 8, a 5K 6.
        val note = note(TEN_K_M, READY, LocalDate.of(2027, 4, 25), goalSet = true)

        assertNull(note.completion.instead)
        assertEquals(
            PerformanceCheck(emptyList(), 8, RaceAlternative(FIVE_K_M, LocalDate.of(2027, 5, 2).toKotlinLocalDate())),
            note.performance,
        )
        assertEquals(
            ReadinessLine(
                "You have the base to race a 10K for time, but 7 weeks is short of the 8 a performance plan needs: consider a " +
                    "5K, or a race on or after 2 May 2027.",
                false,
            ),
            lines(note).last(),
        )
    }

    @Test
    fun `short of completion a goal shows the base to build later, and without one the performance line under the tier never shows`() {
        val noGoal = note(HALF_MARATHON_M, USER_SIGNALS, ELEVEN_WEEKS)
        val goal = note(HALF_MARATHON_M, USER_SIGNALS, ELEVEN_WEEKS, goalSet = true)

        assertEquals(1, lines(noGoal).size)
        assertEquals(listOf(false, false), lines(goal).map { it.good })
        assertEquals(
            "Focus on finishing this one first; to race a half marathon for time later, build to 25 mi/week and a long run of 9 mi.",
            lines(goal).last().text,
        )
        assertEquals(1, lines(note(TEN_K_M, USER_SIGNALS, ELEVEN_WEEKS)).size, "completion passes, still no goal")
        assertEquals(2, lines(note(TEN_K_M, USER_SIGNALS, ELEVEN_WEEKS, goalSet = true)).size, "completion passes: the base first")
        // Every threshold missed is named, the habits too.
        assertEquals(
            "Focus on finishing this one first; to race a marathon for time later, build to 25 mi/week, a long run of 11 mi " +
                "and 4 runs/week.",
            lines(note(MARATHON_M, signals(15.0, 6.0, 3), LocalDate.of(2027, 5, 30), goalSet = true)).last().text,
        )
    }

    @Test
    fun `the performance line never says ready while completion falls short, and says nothing when the base is already there`() {
        // Marathon, 40 mi weeks and a 13 mi long run, 12 weeks out: Pfitzinger's tier passes, but the finishing plan's
        // week 9 is 45 mi, so it takes 13 weeks.
        for (goalSet in listOf(true, false)) {
            val marathon = note(MARATHON_M, READY, LocalDate.of(2027, 5, 30), goalSet)

            assertEquals(12, marathon.fullWeeks)
            assertEquals(13, marathon.completion.weeksNeeded)
            assertNull(marathon.performance, "goal set: $goalSet")
            assertEquals(listOf(false), lines(marathon).map { it.good })
            assertTrue(lines(marathon).none { "ready to train" in it.text })
        }
        // Half, 25 mi weeks and a 9 mi long run: the finishing plan takes 11 weeks; with 8 to 10 only the completion line
        // shows, and with 11 both lines are green.
        val halfBase = signals(25.0, 9.0, 4)
        for (race in listOf(LocalDate.of(2027, 5, 2), LocalDate.of(2027, 5, 9), LocalDate.of(2027, 5, 16))) {
            val half = note(HALF_MARATHON_M, halfBase, race, goalSet = true)

            assertEquals(11, half.completion.weeksNeeded)
            assertEquals(listOf(false), lines(half).map { it.good }, "$race")
            assertTrue(lines(half).none { "ready to train" in it.text }, "$race")
        }
        assertEquals(
            ReadinessLine("You're ready to train to improve your half marathon time.", true),
            lines(note(HALF_MARATHON_M, halfBase, ELEVEN_WEEKS, goalSet = true)).last(),
        )
    }

    @Test
    fun `a shorter race is offered only when the plan has the shortest plan's 6 weeks`() {
        // A 10K from 26 mi weeks and a 6 mi long run takes 9 weeks, a 5K 1.
        val base = signals(26.0, 6.0, 4)

        assertEquals(
            RaceAlternative(null, LocalDate.of(2027, 5, 9).toKotlinLocalDate()),
            note(TEN_K_M, base, LocalDate.of(2027, 3, 28)).completion.instead,
            "3 weeks: no plan fits",
        )
        assertNull(note(TEN_K_M, base, LocalDate.of(2027, 4, 11)).completion.instead?.suggestedM, "5 weeks")
        assertEquals(FIVE_K_M, note(TEN_K_M, base, LocalDate.of(2027, 4, 18)).completion.instead?.suggestedM, "6 weeks")
    }

    @Test
    fun `one week to the race reads as one week`() {
        val note = note(TEN_K_M, READY, LocalDate.of(2027, 3, 14), goalSet = true)

        assertEquals(
            listOf(
                ReadinessLine(
                    "You're in a good spot to finish a 10K: from 40.0 mi a week and a longest recent run of 13.0 mi, you already " +
                        "have the base a beginner's plan builds.",
                    true,
                ),
                ReadinessLine(
                    "You have the base to race a 10K for time, but 1 week is short of the 8 a performance plan needs: consider a " +
                        "race on or after 2 May 2027.",
                    false,
                ),
            ),
            lines(note),
        )
    }

    @Test
    fun `before a race date is set, the base advice names the thresholds missed, and none shows with the base there`() {
        val novice = signals(15.0, 6.0, 4)
        val base = assertNotNull(RaceReadiness.baseNote(MARATHON_M, novice, MethodId.DANIELS))

        assertEquals(RaceReadiness.failures(MARATHON_M, novice, MethodId.DANIELS), base.failures)
        assertEquals(
            ReadinessLine(
                "To race a marathon for time, build your base first: raise your weekly mileage to 25 mi and your long run to 11 mi " +
                    "before focusing on improving this distance.",
                false,
            ),
            base.line(::threshold, ::raceName),
        )
        assertNull(RaceReadiness.baseNote(FIVE_K_M, novice, MethodId.DANIELS), "a 5K has no tier")
        assertNull(RaceReadiness.baseNote(MARATHON_M, READY, MethodId.DANIELS))
        assertEquals(
            listOf(ReadinessSignal.WEEKLY_TIME),
            RaceReadiness.baseNote(FIVE_K_M, novice, MethodId.SINGLES)?.failures?.map { it.signal },
        )
    }

    @Test
    fun `a first race at a distance with a goal set shows both checks, completion first`() {
        // A novice's first marathon, with no running yet and a goal typed.
        val note = note(MARATHON_M, ReadinessSignals(null, null, null, null, 0), LocalDate.of(2027, 7, 11), goalSet = true)

        assertEquals(
            listOf(
                ReadinessLine(
                    "You're in a good spot to finish a marathon: with no recent running, a beginner's plan takes 18 weeks and " +
                        "you have 18.",
                    true,
                ),
                ReadinessLine(
                    "To race a marathon for time, build your base first: raise your weekly mileage to 25 mi, your long run to " +
                        "11 mi and run 4 times a week before focusing on improving this distance.",
                    false,
                ),
            ),
            lines(note),
        )
    }

    @Test
    fun `QA-11 with no recent running a 5K, which has no tier, never reads as ready to improve beside the beginner's plan`() {
        // An empty account, a goal typed: the completion line from scratch, and no performance line at all.
        val none = note(FIVE_K_M, ReadinessSignals(null, null, null, null, 0), LocalDate.of(2027, 6, 6), goalSet = true)

        assertEquals(
            listOf(
                ReadinessLine(
                    "You're in a good spot to finish a 5K: with no recent running, a beginner's plan takes 9 weeks and you have 13.",
                    true,
                ),
            ),
            lines(none),
        )
        // Running the 5K finishing plan's first week (12 mi, a 4 mi long run), the athlete has a base to improve from.
        val running = note(FIVE_K_M, signals(12.0, 4.0, 4), LocalDate.of(2027, 6, 6), goalSet = true)
        assertEquals("You're ready to train to improve your 5K time.", lines(running).last().text)
    }

    @Test
    fun `QA-10 an athlete past the finishing plan's peak already has the base, never a beginner's plan of 1 week`() {
        // 43.3 mi a week and a 14 mi long run, past the half's Just Finish peak of 32 mi and 10 mi.
        val note = note(HALF_MARATHON_M, signals(43.3, 14.0, 6), ELEVEN_WEEKS)

        assertTrue(note.completion.hasBase)
        val completion = lines(note).first().text
        assertTrue("you already have the base a beginner's plan builds" in completion, completion)
        assertFalse("takes 1 week" in completion, completion)
        // A week short of the peak, the plan's last week is still ahead.
        val short = note(HALF_MARATHON_M, signals(31.0, 14.0, 6), ELEVEN_WEEKS)
        assertFalse(short.completion.hasBase)
        assertTrue("a beginner's plan takes" in lines(short).first().text, lines(short).first().text)
    }

    @Test
    fun `Singles reads the same finishing plans, and its performance tier needs Copeland's 4 h a week`() {
        val underHours = signals(40.0, 13.0, 5, hours = 3.5)
        val singles =
            RaceReadiness.note(
                TEN_K_M,
                underHours,
                MethodId.SINGLES,
                START.toKotlinLocalDate(),
                ELEVEN_WEEKS.toKotlinLocalDate(),
                goalSet = true,
            )

        assertEquals(note(TEN_K_M, underHours, ELEVEN_WEEKS).completion, singles.completion)
        assertEquals(
            "To race a 10K for time, build your base first: raise your weekly running to 4 h before focusing on improving " +
                "this distance.",
            singles.lines(::value, ::threshold, ::raceName).last().text,
        )
        val enough =
            RaceReadiness.note(
                TEN_K_M,
                underHours.copy(weeklyTimeSec = 4 * HOUR_SEC),
                MethodId.SINGLES,
                START.toKotlinLocalDate(),
                ELEVEN_WEEKS.toKotlinLocalDate(),
                true,
            )
        assertEquals("You're ready to train to improve your 10K time.", enough.lines(::value, ::threshold, ::raceName).last().text)
    }

    @Test
    fun `a novice's marathon is a good spot to finish from 18 weeks out (AC 160)`() {
        val novice = signals(15.0, 6.0, 4)

        assertNotNull(note(MARATHON_M, novice, LocalDate.of(2027, 7, 4), goalSet = true).completion.instead, "17 weeks")
        assertNull(note(MARATHON_M, novice, LocalDate.of(2027, 7, 11), goalSet = true).completion.instead, "18 weeks")
    }

    @Test
    fun `a lead-in leaves the weeks to the race at full weeks and moves the earliest date with them`() {
        // From Wednesday 10 Mar the lead-in is no full week, so Sunday 23 May is 10 full weeks out and 18 end on 18 Jul.
        val leadIn =
            RaceReadiness.note(
                HALF_MARATHON_M,
                USER_SIGNALS,
                MethodId.DANIELS,
                START.plusDays(2).toKotlinLocalDate(),
                ELEVEN_WEEKS.toKotlinLocalDate(),
                false,
            )

        assertEquals(10, leadIn.fullWeeks)
        assertEquals(LocalDate.of(2027, 7, 18).toKotlinLocalDate(), leadIn.completion.instead?.earliestRaceDate)
    }

    private fun note(
        distanceM: Double,
        signals: ReadinessSignals,
        raceDate: LocalDate,
        goalSet: Boolean = false,
    ) = RaceReadiness.note(distanceM, signals, MethodId.DANIELS, START.toKotlinLocalDate(), raceDate.toKotlinLocalDate(), goalSet)

    private fun lines(note: ReadinessNote) = note.lines(::value, ::threshold, ::raceName)

    // Figures the athlete has to one decimal, thresholds whole, as the plan builder shows them in miles and hours.
    private fun value(
        signal: ReadinessSignal,
        v: Double,
    ): String = if (signal in DISTANCES) "${formatOneDecimal(v / METERS_PER_MILE)} mi" else formatDecimal(v)

    private fun threshold(
        signal: ReadinessSignal,
        v: Double,
    ): String =
        when (signal) {
            in DISTANCES -> "${Math.round(v / METERS_PER_MILE)} mi"
            ReadinessSignal.WEEKLY_TIME -> "${Math.round(v / HOUR_SEC)} h"
            else -> formatDecimal(v)
        }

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
        private const val TICK_MILES = 1e-6
        private val START: LocalDate = LocalDate.of(2027, 3, 8)

        // From Monday 8 Mar, Sunday 23 May is in full week 11.
        private val ELEVEN_WEEKS: LocalDate = LocalDate.of(2027, 5, 23)
        private val USER_SIGNALS = ReadinessSignals(6.3 * METERS_PER_MILE, 7.1 * METERS_PER_MILE, 3, null, 26)
        private val READY = ReadinessSignals(40 * METERS_PER_MILE, 13 * METERS_PER_MILE, 5, null, 26)
    }
}
