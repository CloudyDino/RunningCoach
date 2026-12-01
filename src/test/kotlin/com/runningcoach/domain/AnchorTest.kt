package com.runningcoach.domain

import org.junit.jupiter.api.Test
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
    ) = RunActivity(
        id = id,
        startDateLocal = date.atTime(7, 0),
        type = "Run",
        distanceM = distanceM,
        movingTimeSec = movingTimeSec,
        elapsedTimeSec = movingTimeSec,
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

    @Test
    fun `recovery intervals are removed before normalisation (AC 46)`() {
        val activity =
            run(
                "a1",
                today.minusDays(2),
                distanceM = 5150.0,
                movingTimeSec = 1700,
                race = true,
                intervals =
                    listOf(
                        ActivityInterval("WORK", 1610, 4950.0),
                        ActivityInterval("RECOVERY", 90, 200.0),
                    ),
            )

        val candidate = AnchorSelector.candidates(listOf(activity), emptySet(), emptyList(), today).single()

        assertEquals(1700.0 - 90.0, candidate.timeSec)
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
}
