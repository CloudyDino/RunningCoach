package com.runningcoach.app

import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.ProgressionBasisRecord
import com.runningcoach.data.RunVolumeRecord
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.GoalUpdate
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.RunVolume
import com.runningcoach.domain.WeekLevels
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class PlanIntentMappingTest {
    @Test
    fun `plan safety intent survives record round trip`() {
        val away = DateStretch(LocalDate(2026, 3, 1), LocalDate(2026, 3, 4))
        val limited = DateStretch(LocalDate(2026, 3, 5), LocalDate(2026, 3, 6))
        val date = LocalDate(2026, 3, 5)
        val intent =
            PlanIntent(
                planType = PlanType.BASE,
                downWeekIndexes = setOf(3, 1),
                replacedLongestRuns = mapOf(1 to 12.0),
                replacedVolumes = mapOf(3 to 30.0),
                awayStretches = listOf(away),
                limitedStretches = listOf(limited),
                cappedStretches = listOf(limited),
                limitedWeekdays = mapOf(DayOfWeek.MONDAY to 1200),
                runCaps = mapOf(date to 5.0),
                levels = WeekLevels(20.0, listOf(21.0, 22.0)),
                realignedLayoff = away,
                builtOn = date,
            )
        val initial = PlanRecord(folderId = 10, ownerId = "owner", athleteId = "athlete", method = "synthetic")
        val written = PlanIntentMapping.withIntent(initial, intent, listOf(limited to 1200))
        assertEquals(listOf(1, 3), written.downWeekIndexes)
        assertEquals(intent, PlanIntentMapping.planIntent(written))
    }

    @Test
    fun `older layoff and progression records preserve defaults`() {
        val record = GoalBeforeLayoffRecord("2026-03-01", 1200)
        val goal = PlanIntentMapping.goalBeforeLayoff(record)
        assertEquals(LocalDate(2026, 3, 1), goal.layoffLast)
        assertEquals("2026-03-01", PlanIntentMapping.goalBeforeLayoffRecord(goal).layoffLast)
        val plan = PlanRecord(folderId = 10, ownerId = "owner", athleteId = "athlete", method = "synthetic", goalTimeSec = 1200)
        assertEquals(plan, PlanIntentMapping.withGoal(plan, null))
        val updated = PlanIntentMapping.withGoal(plan, GoalUpdate(1300, goal))
        assertEquals(1300, updated.goalTimeSec)
        assertEquals("2026-03-01", updated.goalBeforeLayoff?.layoffLast)
        val basis = ProgressionBasisRecord(20.0, recentLongestRun = 8.0, currentVolumeEdited = true)
        assertEquals(basis, PlanIntentMapping.progressionBasisRecord(PlanIntentMapping.progressionBasis(basis)))
    }

    @Test
    fun `dated spike history survives the generated-plan record`() {
        val run = RunVolume(LocalDate(2026, 3, 5), 5000.0)
        val stored = PlanIntentMapping.progressionBasisRecord(ProgressionBasis(currentVolume = 20_000.0, recentRuns = listOf(run)))

        assertEquals(listOf(RunVolumeRecord("2026-03-05", 5000.0)), stored?.recentRuns)
        assertEquals(listOf(run), stored?.let(PlanIntentMapping::progressionBasis)?.recentRuns)
    }
}
