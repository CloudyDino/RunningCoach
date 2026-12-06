package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinLocalDateTime
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnchorTest {
    private val today = LocalDate.of(2026, 6, 15)

    private fun run(
        id: String,
        date: LocalDate,
        distanceM: Double? = 5000.0,
        movingTimeSec: Int? = 1500,
        race: Boolean = false,
        intervals: List<ActivityInterval> = emptyList(),
        elapsedTimeSec: Int? = movingTimeSec,
        type: String? = "Run",
    ) = RunActivity(
        id = id,
        startDateLocal = date.atTime(7, 0).toKotlinLocalDateTime(),
        type = type,
        distanceM = distanceM,
        movingTimeSec = movingTimeSec,
        elapsedTimeSec = elapsedTimeSec,
        race = race,
        pairedEventId = null,
        intervals = intervals,
    )

    @Test
    fun `only races, marked hard efforts and manual results are candidates (AC 42)`() {
        val activities =
            listOf(
                run("a1", today.minusDays(3), race = true),
                run("a2", today.minusDays(5)),
                run("a3", today.minusDays(9)),
            )
        val manual = listOf(ManualRaceResult(today.minusDays(20).toKotlinLocalDate(), 10000.0, 3000.0))

        val candidates = AnchorSelector.candidates(activities, setOf("a3"), manual, today.toKotlinLocalDate())

        assertEquals(
            listOf(AnchorSource.RACE to "a1", AnchorSource.HARD_EFFORT to "a3", AnchorSource.MANUAL to null),
            candidates.map { it.source to it.activityId },
        )
    }

    @Test
    fun `unmarked easy history has no candidate (AC 42)`() {
        val easyRuns = (1..30).map { run("e$it", today.minusDays(it.toLong()), distanceM = 8000.0, movingTimeSec = 3000) }

        val candidates = AnchorSelector.candidates(easyRuns, emptySet(), emptyList(), today.toKotlinLocalDate())

        assertTrue(candidates.isEmpty())
        assertNull(AnchorSelector.defaultAnchor(candidates, today.toKotlinLocalDate()))
    }

    // Updated deliberately for the user decision of 2026-12-02 (.sdlc/PLAN.md "Discovered", docs/DOMAIN.md "Fitness
    // anchor"): the default anchor is the best (highest VDOT) effort of the last 12 weeks, not the newest one. These four
    // efforts are equally fast, so the tie goes to the newer one, the manual result 4 weeks ago, in either order.
    @Test
    fun `default anchor is the best candidate within the lookback, the newer one on a tie (AC 44)`() {
        val activities =
            listOf(
                run("old", today.minusWeeks(27), race = true),
                run("mid", today.minusWeeks(10), race = true),
                run("edge", today.minusWeeks(26), race = true),
            )
        val manual = listOf(ManualRaceResult(today.minusWeeks(4).toKotlinLocalDate(), 5000.0, 1500.0))

        val candidates = AnchorSelector.candidates(activities, emptySet(), manual, today.toKotlinLocalDate())

        assertEquals(listOf(null, "mid", "edge"), candidates.map { it.activityId })
        assertEquals(AnchorSource.MANUAL, AnchorSelector.defaultAnchor(candidates, today.toKotlinLocalDate())?.source)
        assertEquals(
            today.minusWeeks(4).toKotlinLocalDate(),
            AnchorSelector.defaultAnchor(candidates.reversed(), today.toKotlinLocalDate())?.date,
        )
    }

    @Test
    fun `a faster older 5K beats a slower, newer progressive 10K within 12 weeks (user decision 2026-12-02)`() {
        // 20:00 for 5K (VDOT ≈ 49.8) eight weeks ago; a 10K run progressively in 48:00 (VDOT ≈ 42.1) last week.
        val fiveK = run("5k", today.minusWeeks(8), distanceM = 5000.0, movingTimeSec = 1200, race = true)
        val tenK = run("10k", today.minusWeeks(1), distanceM = 10000.0, movingTimeSec = 2880, race = true)

        val candidates = AnchorSelector.candidates(listOf(tenK, fiveK), emptySet(), emptyList(), today.toKotlinLocalDate())

        assertTrue(AnchorSelector.anchorVdot(candidates.first { it.activityId == "5k" }) > AnchorSelector.anchorVdot(candidates.first()))
        assertEquals("5k", AnchorSelector.defaultAnchor(candidates, today.toKotlinLocalDate())?.activityId)
        assertEquals("5k", AnchorSelector.defaultAnchor(candidates.reversed(), today.toKotlinLocalDate())?.activityId)
    }

    @Test
    fun `the best effort of the last 12 weeks wins over a faster one before them, else the best of the 26 (user decision 2026-12-02)`() {
        val slowRecent = run("recent", today.minusWeeks(12), distanceM = 5000.0, movingTimeSec = 1500, race = true)
        val fastOlder = run("older", today.minusWeeks(13), distanceM = 5000.0, movingTimeSec = 1200, race = true)
        val slowerOlder = run("oldest", today.minusWeeks(20), distanceM = 5000.0, movingTimeSec = 1320, race = true)
        val tooOld = run("tooOld", today.minusWeeks(27), distanceM = 5000.0, movingTimeSec = 1000, race = true)

        val all =
            AnchorSelector.candidates(
                listOf(slowRecent, fastOlder, slowerOlder, tooOld),
                emptySet(),
                emptyList(),
                today.toKotlinLocalDate(),
            )
        val olderOnly =
            AnchorSelector.candidates(
                listOf(fastOlder, slowerOlder, tooOld),
                emptySet(),
                emptyList(),
                today.toKotlinLocalDate(),
            )

        // Day 84 is still within the 12 weeks; day 91 is not.
        assertEquals("recent", AnchorSelector.defaultAnchor(all, today.toKotlinLocalDate())?.activityId)
        assertEquals("older", AnchorSelector.defaultAnchor(olderOnly, today.toKotlinLocalDate())?.activityId)
        // A candidate list that was not windowed still never anchors on an effort past the 26 weeks.
        val unwindowed = AnchorSelector.candidates(listOf(tooOld), emptySet(), emptyList(), today.minusWeeks(2).toKotlinLocalDate())
        assertNull(AnchorSelector.defaultAnchor(unwindowed, today.toKotlinLocalDate()))
    }

    @Test
    fun `equally fast efforts go to the newer one, whatever their order or source (user decision 2026-12-02)`() {
        val race = run("race", today.minusWeeks(6), distanceM = 5000.0, movingTimeSec = 1350, race = true)
        val effort = run("effort", today.minusWeeks(3), distanceM = 5000.0, movingTimeSec = 1350)
        val manual = ManualRaceResult(today.minusWeeks(9).toKotlinLocalDate(), 5000.0, 1350.0)

        val candidates = AnchorSelector.candidates(listOf(race, effort), setOf("effort"), listOf(manual), today.toKotlinLocalDate())

        assertEquals(3, candidates.size)
        assertEquals("effort", AnchorSelector.defaultAnchor(candidates, today.toKotlinLocalDate())?.activityId)
        assertEquals("effort", AnchorSelector.defaultAnchor(candidates.reversed(), today.toKotlinLocalDate())?.activityId)
    }

    @Test
    fun `an effort within 5 percent of a standard distance is normalised to it (AC 45)`() {
        val raw = AnchorCandidate(AnchorSource.MANUAL, today.toKotlinLocalDate(), 4900.0, 1470.0, null)

        val normalised = AnchorSelector.normalise(raw)

        assertEquals(5000.0, normalised.distanceM)
        assertEquals(1500.0, normalised.timeSec, 1e-9)
        assertEquals(Vdot.vdot(5000.0, 1500.0), AnchorSelector.anchorVdot(raw), 1e-9)
    }

    @Test
    fun `an effort outside 5 percent of every standard distance is used as is`() {
        val raw = AnchorCandidate(AnchorSource.MANUAL, today.toKotlinLocalDate(), 7000.0, 2200.0, null)

        assertEquals(raw, AnchorSelector.normalise(raw))
    }

    @ParameterizedTest(name = "{0} m x {1}")
    @MethodSource("windowCases")
    fun `efforts within 5 percent of each standard distance are normalised, others kept (AC 45)`(
        standard: Double,
        ratio: Double,
        normalised: Boolean,
    ) {
        val raw = AnchorCandidate(AnchorSource.MANUAL, today.toKotlinLocalDate(), standard * ratio, 1000.0 * ratio, null)

        val result = AnchorSelector.normalise(raw)

        if (normalised) {
            assertEquals(standard, result.distanceM)
            assertEquals(1000.0, result.timeSec, 1e-9)
        } else {
            assertEquals(raw, result)
        }
    }

    @Test
    fun `recovery intervals are removed before normalisation (AC 46)`() {
        // Elapsed 1791 s = 1610 s work + 90 s jogged recovery + 91 s standing recovery; moving time excludes
        // the standing 91 s, so removing both recoveries' elapsed time from elapsed time leaves moving - 90 s.
        val activity =
            run(
                "a1",
                today.minusDays(2),
                distanceM = 5150.0,
                movingTimeSec = 1700,
                elapsedTimeSec = 1791,
                race = true,
                intervals =
                    listOf(
                        ActivityInterval("WORK", 1610, 4950.0),
                        ActivityInterval("RECOVERY", 90, 200.0),
                        ActivityInterval("RECOVERY", 91, 0.0),
                    ),
            )

        val candidate = AnchorSelector.candidates(listOf(activity), emptySet(), emptyList(), today.toKotlinLocalDate()).single()

        assertEquals(1610.0, candidate.timeSec)
        assertEquals(4950.0, candidate.distanceM)
        val normalised = AnchorSelector.normalise(candidate)
        assertEquals(5000.0, normalised.distanceM)
        assertEquals(1610.0 * 5000.0 / 4950.0, normalised.timeSec, 1e-9)
    }

    @Test
    fun `marked activities without distance or moving time are skipped`() {
        val activities =
            listOf(
                run("noDistance", today.minusDays(1), distanceM = null, race = true),
                run("zeroDistance", today.minusDays(2), distanceM = 0.0, race = true),
                run("noTime", today.minusDays(3), movingTimeSec = null, race = true),
            )

        assertTrue(AnchorSelector.candidates(activities, emptySet(), emptyList(), today.toKotlinLocalDate()).isEmpty())
    }

    @Test
    fun `hard efforts without recoveries and races anchor on elapsed time, stops included (AC 17)`() {
        // A 10 km with 90 s stopped at a crossing: moving 2910 s, elapsed 3000 s.
        val hardEffort = run("tempo", today.minusDays(2), distanceM = 10000.0, movingTimeSec = 2910, elapsedTimeSec = 3000)
        val race = run("race", today.minusDays(1), distanceM = 10000.0, movingTimeSec = 2910, elapsedTimeSec = 3000, race = true)

        val candidates = AnchorSelector.candidates(listOf(hardEffort, race), setOf("tempo"), emptyList(), today.toKotlinLocalDate())

        assertEquals(listOf(AnchorSource.RACE, AnchorSource.HARD_EFFORT), candidates.map { it.source })
        candidates.forEach { assertEquals(3000.0, it.timeSec, it.source.name) }
    }

    @Test
    fun `standing rests inside a hard effort are removed once`() {
        // 6 x 400 m in 100 s each; warm-up and cool-down typed RECOVERY (1200 s, 2000 m) and five 120 s
        // standing rests. Moving time excludes the 600 s of standing.
        val session =
            run(
                "6x400",
                today.minusDays(1),
                distanceM = 4400.0,
                movingTimeSec = 1800,
                elapsedTimeSec = 2400,
                intervals =
                    listOf(ActivityInterval("RECOVERY", 1200, 2000.0)) +
                        List(6) { ActivityInterval("WORK", 100, 400.0) } +
                        List(5) { ActivityInterval("RECOVERY", 120, 0.0) },
            )

        val candidate = AnchorSelector.candidates(listOf(session), setOf("6x400"), emptyList(), today.toKotlinLocalDate()).single()

        assertEquals(2400.0, candidate.distanceM)
        assertEquals(600.0, candidate.timeSec)
    }

    @Test
    fun `an effort with nothing left after removing recoveries or without elapsed time is skipped`() {
        val noTimeLeft =
            run(
                "noTimeLeft",
                today.minusDays(1),
                distanceM = 4400.0,
                movingTimeSec = 1700,
                elapsedTimeSec = 1800,
                intervals =
                    listOf(
                        ActivityInterval("WORK", 600, 2400.0),
                        ActivityInterval("RECOVERY", 1200, 2000.0),
                        ActivityInterval("RECOVERY", 600, 0.0),
                    ),
            )
        val noDistanceLeft =
            run(
                "noDistanceLeft",
                today.minusDays(2),
                distanceM = 1000.0,
                movingTimeSec = 600,
                intervals = listOf(ActivityInterval("WORK", 300, 0.0), ActivityInterval("RECOVERY", 300, 1000.0)),
            )
        val noElapsed = run("noElapsed", today.minusDays(3), elapsedTimeSec = null)

        val candidates =
            AnchorSelector.candidates(
                listOf(noTimeLeft, noDistanceLeft, noElapsed),
                setOf("noTimeLeft", "noDistanceLeft", "noElapsed"),
                emptyList(),
                today.toKotlinLocalDate(),
            )

        assertTrue(candidates.isEmpty(), "$candidates")
    }

    @Test
    fun `an effort whose intervals are all recoveries is taken whole (user report 2026-12-05)`() {
        // A steady 4.99 km time trial in 33:24 that intervals.icu typed lap by lap as RECOVERY, every lap being slower
        // than the athlete's threshold setting.
        val timeTrial =
            run(
                "tt",
                today.minusDays(49),
                distanceM = 4989.0,
                movingTimeSec = 2004,
                intervals =
                    listOf(
                        ActivityInterval("RECOVERY", 650, 1609.3),
                        ActivityInterval("RECOVERY", 645, 1609.3),
                        ActivityInterval("RECOVERY", 640, 1609.3),
                        ActivityInterval("RECOVERY", 69, 161.1),
                    ),
            )

        val candidate = AnchorSelector.candidates(listOf(timeTrial), setOf("tt"), emptyList(), today.toKotlinLocalDate()).single()

        assertEquals(AnchorCandidate(AnchorSource.HARD_EFFORT, today.minusDays(49).toKotlinLocalDate(), 4989.0, 2004.0, "tt"), candidate)
    }

    @Test
    fun `only running activities are anchor candidates`() {
        val activities =
            listOf(
                run("ride", today.minusDays(3), distanceM = 40000.0, movingTimeSec = 3600, race = true, type = "Ride"),
                run("untyped", today.minusDays(4), race = true, type = null),
                run("trail", today.minusDays(10), race = true, type = "TrailRun"),
                run("virtual", today.minusDays(11), race = true, type = "VirtualRun"),
                run("road", today.minusDays(30), race = true),
            )

        val candidates = AnchorSelector.candidates(activities, setOf("ride"), emptyList(), today.toKotlinLocalDate())

        assertEquals(listOf("trail", "virtual", "road"), candidates.map { it.activityId })
        assertEquals("trail", AnchorSelector.defaultAnchor(candidates, today.toKotlinLocalDate())?.activityId)
    }

    // A 10K in 59:00: the anchor the hard-efforts list judges paces by, and the slow edge of its marathon-pace band.
    private val tenKAnchor = AnchorCandidate(AnchorSource.RACE, today.minusDays(20).toKotlinLocalDate(), TEN_K_M, 3540.0, "10k")
    private val marathonSlowest = Vdot.zones(AnchorSelector.anchorVdot(tenKAnchor)).m.slowSecPerMi

    /** A named run of [miles] at [secPerMile] average pace, with [heartRate] when given. */
    private fun named(
        id: String,
        name: String,
        miles: Double,
        secPerMile: Double,
        race: Boolean = false,
        heartRate: Double? = null,
    ): RunActivity {
        val time = (miles * secPerMile).toInt()
        return RunActivity(
            id = id,
            startDateLocal = today.minusDays(1).atTime(7, 0).toKotlinLocalDateTime(),
            type = "Run",
            distanceM = miles * METERS_PER_MILE,
            movingTimeSec = time,
            elapsedTimeSec = time,
            race = race,
            pairedEventId = null,
            name = name,
            averageHeartrate = heartRate,
        )
    }

    @Test
    fun `the hard-efforts list keeps the attempt, the races and the named workouts of a typical list and drops its easy runs`() {
        val easy = marathonSlowest + 120
        val shown =
            listOf(
                named("attempt", "Sub 60min 10k Attempt", 6.2, 570.0),
                named("race1", "Turkey Trot", 3.1, 560.0, race = true),
                named("race2", "Spring 10K", 6.2, 575.0, race = true),
                // Whole-run averages, warm-up and recoveries included, are as slow as easy running.
                named("tempo", "Morning Tempo Run", 5.0, easy),
                named("reps", "6 x 3min Run", 4.0, easy),
                named("threshold", "Morning Threshold Run", 5.0, easy),
            )
        val hidden =
            listOf(
                named("treadmill", "Treadmill Running", 3.0, easy),
                named("garlandEasy", "Garland - Easy", 3.0, easy),
                named("garlandLong", "Garland - Long", 6.0, easy),
                named("easy2", "Easy 2.0 mi", 2.0, easy),
                named("long4", "Long Run 4.0 mi", 4.0, easy),
                named("strides", "Easy 2.5 mi + 6 Strides", 2.5, easy),
            )

        (shown + hidden).forEach {
            assertEquals(it in shown, AnchorSelector.likelyEffort(it, emptySet(), tenKAnchor, null), it.name)
        }
    }

    @Test
    fun `name, race, tick, pace and heart-rate rules choose likely efforts`() {
        val effort = { run: RunActivity -> AnchorSelector.likelyEffort(run, setOf("ticked"), tenKAnchor, THRESHOLD_HR_FLOOR) }
        val slow = marathonSlowest + 60

        assertFalse(effort(named("n", "Attractive trace route", 5.0, slow)), "workout words count only whole")
        assertFalse(effort(named("n", "Chapel Hill Running", 5.0, slow)), "a place name is not a hill workout")
        assertFalse(effort(named("n", "Beverly Hills", 5.0, slow)), "a place name is not a hill workout")
        assertFalse(effort(named("n", "Long Beach Running", 5.0, slow)), "bare long is not an easy-name hint")
        assertFalse(effort(named("n", "Pre-race shakeout", 5.0, slow)), "an easy word beats a race name hint")
        assertTrue(effort(named("ticked", "Garland - Easy", 3.0, slow)), "a tick overrides an easy name")
        assertTrue(effort(named("n", "Recovery shakeout", 3.0, slow, race = true)), "a race overrides an easy name")
        assertTrue(effort(named("n", "Lunch Run", 5.0, marathonSlowest)), "at the M band's slow edge")
        assertFalse(effort(named("n", "Lunch Run", 5.0, marathonSlowest + 1)), "just slower than marathon pace")
        assertTrue(effort(named("n", "Easy with a fast finish", 5.0, marathonSlowest - 30)), "hard pace overrides an easy name")
        assertTrue(effort(named("n", "Long Beach Running", 5.0, marathonSlowest)), "place names are judged by pace")
        assertTrue(effort(named("n", "Lunch Run", 5.0, slow, heartRate = THRESHOLD_HR_FLOOR)), "at the threshold-zone floor")
        assertFalse(effort(named("n", "Lunch Run", 5.0, slow, heartRate = THRESHOLD_HR_FLOOR - 1)), "below it")
        assertTrue(effort(named("n", "Long walk", 5.0, slow, heartRate = THRESHOLD_HR_FLOOR)), "hard heart rate overrides an easy name")
        assertTrue(effort(named("n", "Chapel Hill Running", 5.0, marathonSlowest)), "place names are judged by pace")
        assertTrue(
            effort(named("n", "Chapel Hill Running", 5.0, slow, heartRate = THRESHOLD_HR_FLOOR)),
            "place names are judged by heart rate",
        )
        assertTrue(
            effort(named("n", "Long Beach Running", 5.0, slow, heartRate = THRESHOLD_HR_FLOOR)),
            "place names are judged by heart rate",
        )
        // Short runs without positive evidence are hidden, but a genuinely hard pace or heart rate is still evidence.
        assertTrue(effort(named("n", "Lunch Run", 0.9, marathonSlowest - 60)))
        assertTrue(effort(named("n", "Lunch Run", 1.2, 450.0)))
        assertTrue(effort(named("n", "Lunch Run", 1.5, 450.0)))
        assertFalse(effort(named("n", "Lunch Run", 0.9, slow)))
        // Without an anchor or a heart-rate floor only names, races and ticks count.
        assertFalse(AnchorSelector.likelyEffort(named("n", "Lunch Run", 5.0, 400.0, heartRate = 190.0), emptySet(), null, null))
        assertTrue(AnchorSelector.likelyEffort(named("n", "Tempo", 5.0, 700.0), emptySet(), null, null))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "race",
            "Parkrun",
            "Club TT",
            "Time Trial",
            "attempt",
            "tempo",
            "threshold",
            "interval",
            "intervals",
            "rep",
            "reps",
            "6 x 3min",
            "8x400",
            "Fartlek",
            "Hill repeats",
            "Hill sprints",
            "Hills",
            "6 x 30s hill",
            "track",
            "Sub-T",
            "VO2max",
            "Progression",
        ],
    )
    fun `each configured workout-name hint independently shows a slow unticked non-race run`(name: String) {
        assertTrue(
            AnchorSelector.likelyEffort(named("n", name, 5.0, marathonSlowest + 60), emptySet(), tenKAnchor, null),
            name,
        )
    }

    @Test
    fun `race name hints do not turn easy-sounding names into workouts unless the activity is flagged`() {
        val easy = named("n", "Pre-race shakeout", 5.0, marathonSlowest + 60)

        assertFalse(AnchorSelector.likelyEffort(easy, emptySet(), tenKAnchor, null))
        assertTrue(AnchorSelector.likelyEffort(easy.copy(race = true), emptySet(), tenKAnchor, null))
    }

    companion object {
        private const val THRESHOLD_HR_FLOOR = 165.0
        private val inWindow = listOf(0.951, 0.98, 1.02, 1.049)
        private val outOfWindow = listOf(0.94, 0.949, 1.051, 1.06)

        // The six AC 45 standard distances, written out so a mistyped production constant fails.
        @JvmStatic
        fun windowCases(): List<Arguments> =
            listOf(METERS_PER_MILE, 5000.0, 10000.0, 15000.0, 21097.5, 42195.0).flatMap { standard ->
                inWindow.map { Arguments.of(standard, it, true) } + outOfWindow.map { Arguments.of(standard, it, false) }
            }
    }

    /** A [miles]-mile run [daysAgo] before today at [secPerMile] moving pace, named [name]. */
    private fun easy(
        id: String,
        daysAgo: Long,
        miles: Double,
        secPerMile: Int,
        name: String? = "Morning Run",
        race: Boolean = false,
    ) = run(id, today.minusDays(daysAgo), miles * METERS_PER_MILE, (miles * secPerMile).toInt(), race).copy(name = name)

    // QA-1's runner: about 6 mi a week on 3 runs at 10:00/mi, the long run at 10:20/mi.
    private val sixMileWeeks =
        (0 until 8).flatMap { w ->
            val d = 7L * w
            listOf(easy("t$w", d + 5, 1.5, 600), easy("h$w", d + 3, 1.5, 600), easy("l$w", d + 1, 3.0, 620, "Long Run"))
        }

    @Test
    fun `QA-1 the typical easy pace is the median of the last 8 weeks' easy runs, efforts and short runs left out`() {
        val noise =
            listOf(
                easy("race", 2, 3.1, 420, "Turkey Trot", race = true),
                easy("tempo", 4, 4.0, 450, "Tempo"),
                easy("ticked", 6, 3.0, 480),
                easy("short", 2, 0.5, 300),
                easy("old", 60, 5.0, 300),
            )

        assertEquals(600.0, AnchorSelector.typicalEasyPace(sixMileWeeks + noise, setOf("ticked"), today.toKotlinLocalDate()))
        assertNull(AnchorSelector.typicalEasyPace(sixMileWeeks.take(2), emptySet(), today.toKotlinLocalDate()), "fewer than 3 easy runs")
    }

    @Test
    fun `QA-1 with no effort the estimate is the lowest VDOT whose easy band holds the typical easy pace`() {
        val estimate = assertNotNull(AnchorSelector.easyRunEstimate(sixMileWeeks, emptySet(), today.toKotlinLocalDate()))

        assertEquals(AnchorSource.EASY_RUNS, estimate.source)
        assertNull(estimate.activityId)
        val vdot = AnchorSelector.anchorVdot(estimate)
        // The typical 10:00/mi is the fast edge of its easy band: any lower VDOT's band starts slower than the runner runs.
        assertEquals(600.0, Vdot.paceSecPerMi(vdot, ZonePoint.E_FAST), 0.5)
        assertTrue(Vdot.zones(vdot - 0.5).e.fastSecPerMi > 600.0)
        assertNull(AnchorSelector.easyRunEstimate(emptyList(), emptySet(), today.toKotlinLocalDate()), "no runs, no estimate")
    }

    @Test
    fun `QA-1 a ticked effort about as slow as the easy runs looks easy, a real effort does not`() {
        val pace = AnchorSelector.typicalEasyPace(sixMileWeeks, emptySet(), today.toKotlinLocalDate())
        val longRun = assertNotNull(AnchorSelector.stripRecoveries(easy("l0", 1, 3.0, 620, "Long Run")))
        val fiveK = assertNotNull(AnchorSelector.stripRecoveries(easy("5k", 1, 3.1, 510)))

        // VDOT 27.9: its easy band starts at 12:36/mi, against 10:00/mi easy running.
        assertTrue(AnchorSelector.looksEasy(longRun, pace))
        assertFalse(AnchorSelector.looksEasy(fiveK, pace))
        assertFalse(AnchorSelector.looksEasy(longRun, null), "no easy pace to compare")
        assertFalse(AnchorSelector.looksEasy(longRun.copy(source = AnchorSource.MANUAL, activityId = null), pace), "a typed result")
    }

    @Test
    fun `batch A COR-2 a race near easy pace is never called easy, and a ticked effort is judged on its moving pace`() {
        val pace = assertNotNull(AnchorSelector.typicalEasyPace(sixMileWeeks, emptySet(), today.toKotlinLocalDate()))
        // A 5K raced at 9:40/mi by a runner whose easy runs are 10:00/mi.
        val race = assertNotNull(AnchorSelector.stripRecoveries(easy("race", 1, 3.1, 580, "Town 5K", race = true)))
        assertFalse(AnchorSelector.looksEasy(race, pace))
        // A ticked 3 mi tempo at 8:50/mi moving, with 3 minutes stopped at lights: its elapsed pace is 9:50/mi.
        val tempo = easy("tempo", 1, 3.0, 530).let { it.copy(elapsedTimeSec = checkNotNull(it.movingTimeSec) + 180) }
        val ticked = assertNotNull(AnchorSelector.stripRecoveries(tempo))
        assertFalse(AnchorSelector.looksEasy(ticked, pace, tempo), "moving 8:50 against easy 10:00")
        assertTrue(AnchorSelector.looksEasy(ticked, pace), "judged on its elapsed 9:50, it would look easy")
    }

    @Test
    fun `batch A COR-3 runs at or above the threshold heart-rate floor are left out of the easy pace`() {
        // Three unnamed tempo runs a week at 8:45/mi and 165 bpm beside the easy runs.
        val tempos =
            (0 until 8).flatMap { w ->
                listOf(2L, 4L, 6L).map { d -> easy("x$w$d", 7L * w + d, 4.0, 525).copy(averageHeartrate = 165.0) }
            }
        val easyHr = sixMileWeeks.map { it.copy(averageHeartrate = 140.0) }

        assertEquals(
            600.0,
            AnchorSelector.typicalEasyPace(easyHr + tempos, emptySet(), today.toKotlinLocalDate(), thresholdHrFloor = 160.0),
        )
        assertTrue(
            assertNotNull(AnchorSelector.typicalEasyPace(easyHr + tempos, emptySet(), today.toKotlinLocalDate())) < 600.0,
            "without the floor",
        )
    }
}
