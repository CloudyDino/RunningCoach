package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AnchorCommonTest {
    private val today = LocalDate(2026, 6, 15)

    private fun run(
        id: String,
        date: String,
        race: Boolean = false,
        intervals: List<ActivityInterval> = emptyList(),
    ) = RunActivity(
        id = id,
        startDateLocal = LocalDateTime.parse("${date}T07:00:00"),
        type = "Run",
        distanceM = METERS_PER_MILE * 3,
        movingTimeSec = 1800,
        elapsedTimeSec = 1900,
        race = race,
        pairedEventId = null,
        intervals = intervals,
    )

    @Test
    fun candidateWindowIncludesBoundaryButNotFutureOrOlder() {
        val runs =
            listOf(
                run("boundary", "2025-12-15", race = true),
                run("older", "2025-12-14", race = true),
                run("future", "2026-06-16", race = true),
            )
        assertEquals(listOf("boundary"), AnchorSelector.candidates(runs, emptySet(), emptyList(), today).map { it.activityId })
    }

    @Test
    fun recoveryIsRemovedFromElapsedRatherThanMovingTime() {
        val activity =
            run(
                "effort",
                "2026-06-01",
                race = true,
                intervals = listOf(ActivityInterval("WORK", 1500, 4000.0), ActivityInterval("RECOVERY", 100, 100.0)),
            )
        val candidate = requireNotNull(AnchorSelector.stripRecoveries(activity))
        assertEquals(1800.0, candidate.timeSec)
        assertEquals(METERS_PER_MILE * 3 - 100, candidate.distanceM)
    }

    @Test
    fun easyPaceUsesOnlyEligibleRecentRuns() {
        val runs =
            listOf(
                run("one", "2026-06-01"),
                run("two", "2026-06-02"),
                run("three", "2026-06-03"),
                run("race", "2026-06-04", race = true),
                run("today", "2026-06-15"),
            )
        assertEquals(600.0, AnchorSelector.typicalEasyPace(runs, emptySet(), today))
        assertNull(AnchorSelector.typicalEasyPace(runs, setOf("one"), today))
    }
}
