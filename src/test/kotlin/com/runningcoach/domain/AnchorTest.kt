package com.runningcoach.domain

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.time.LocalDate
import kotlin.test.assertEquals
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
        startDateLocal = date.atTime(7, 0),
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
        val manual = listOf(ManualRaceResult(today.minusDays(20), 10000.0, 3000.0))

        val candidates = AnchorSelector.candidates(activities, setOf("a3"), manual, today)

        assertEquals(
            listOf(AnchorSource.RACE to "a1", AnchorSource.HARD_EFFORT to "a3", AnchorSource.MANUAL to null),
            candidates.map { it.source to it.activityId },
        )
    }

    @Test
    fun `unmarked easy history has no candidate (AC 42)`() {
        val easyRuns = (1..30).map { run("e$it", today.minusDays(it.toLong()), distanceM = 8000.0, movingTimeSec = 3000) }

        val candidates = AnchorSelector.candidates(easyRuns, emptySet(), emptyList(), today)

        assertTrue(candidates.isEmpty())
        assertNull(AnchorSelector.defaultAnchor(candidates))
    }

    @Test
    fun `default anchor is the most recent candidate within 26 weeks (AC 44)`() {
        val activities =
            listOf(
                run("old", today.minusWeeks(27), race = true),
                run("mid", today.minusWeeks(10), race = true),
                run("edge", today.minusWeeks(26), race = true),
            )
        val manual = listOf(ManualRaceResult(today.minusWeeks(4), 5000.0, 1500.0))

        val candidates = AnchorSelector.candidates(activities, emptySet(), manual, today)

        assertEquals(listOf(null, "mid", "edge"), candidates.map { it.activityId })
        assertEquals(AnchorSource.MANUAL, AnchorSelector.defaultAnchor(candidates)?.source)
        assertEquals(today.minusWeeks(4), AnchorSelector.defaultAnchor(candidates.reversed())?.date)
    }

    @Test
    fun `an effort within 5 percent of a standard distance is normalised to it (AC 45)`() {
        val raw = AnchorCandidate(AnchorSource.MANUAL, today, 4900.0, 1470.0, null)

        val normalised = AnchorSelector.normalise(raw)

        assertEquals(5000.0, normalised.distanceM)
        assertEquals(1500.0, normalised.timeSec, 1e-9)
        assertEquals(Vdot.vdot(5000.0, 1500.0), AnchorSelector.anchorVdot(raw), 1e-9)
    }

    @Test
    fun `an effort outside 5 percent of every standard distance is used as is`() {
        val raw = AnchorCandidate(AnchorSource.MANUAL, today, 7000.0, 2200.0, null)

        assertEquals(raw, AnchorSelector.normalise(raw))
    }

    @ParameterizedTest(name = "{0} m x {1}")
    @MethodSource("windowCases")
    fun `efforts within 5 percent of each standard distance are normalised, others kept (AC 45)`(
        standard: Double,
        ratio: Double,
        normalised: Boolean,
    ) {
        val raw = AnchorCandidate(AnchorSource.MANUAL, today, standard * ratio, 1000.0 * ratio, null)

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

        val candidate = AnchorSelector.candidates(listOf(activity), emptySet(), emptyList(), today).single()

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

        assertTrue(AnchorSelector.candidates(activities, emptySet(), emptyList(), today).isEmpty())
    }

    @Test
    fun `hard efforts without recoveries and races anchor on elapsed time, stops included (AC 17)`() {
        // A 10 km with 90 s stopped at a crossing: moving 2910 s, elapsed 3000 s.
        val hardEffort = run("tempo", today.minusDays(2), distanceM = 10000.0, movingTimeSec = 2910, elapsedTimeSec = 3000)
        val race = run("race", today.minusDays(1), distanceM = 10000.0, movingTimeSec = 2910, elapsedTimeSec = 3000, race = true)

        val candidates = AnchorSelector.candidates(listOf(hardEffort, race), setOf("tempo"), emptyList(), today)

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

        val candidate = AnchorSelector.candidates(listOf(session), setOf("6x400"), emptyList(), today).single()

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
                intervals = listOf(ActivityInterval("RECOVERY", 1200, 2000.0), ActivityInterval("RECOVERY", 600, 0.0)),
            )
        val noDistanceLeft =
            run(
                "noDistanceLeft",
                today.minusDays(2),
                distanceM = 1000.0,
                movingTimeSec = 600,
                intervals = listOf(ActivityInterval("RECOVERY", 300, 1000.0)),
            )
        val noElapsed = run("noElapsed", today.minusDays(3), elapsedTimeSec = null)

        val candidates =
            AnchorSelector.candidates(
                listOf(noTimeLeft, noDistanceLeft, noElapsed),
                setOf("noTimeLeft", "noDistanceLeft", "noElapsed"),
                emptyList(),
                today,
            )

        assertTrue(candidates.isEmpty(), "$candidates")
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

        val candidates = AnchorSelector.candidates(activities, setOf("ride"), emptyList(), today)

        assertEquals(listOf("trail", "virtual", "road"), candidates.map { it.activityId })
        assertEquals("trail", AnchorSelector.defaultAnchor(candidates)?.activityId)
    }

    companion object {
        private val inWindow = listOf(0.951, 0.98, 1.02, 1.049)
        private val outOfWindow = listOf(0.94, 0.949, 1.051, 1.06)

        // The six AC 45 standard distances, written out so a mistyped production constant fails.
        @JvmStatic
        fun windowCases(): List<Arguments> =
            listOf(METERS_PER_MILE, 5000.0, 10000.0, 15000.0, 21097.5, 42195.0).flatMap { standard ->
                inWindow.map { Arguments.of(standard, it, true) } + outOfWindow.map { Arguments.of(standard, it, false) }
            }
    }
}
