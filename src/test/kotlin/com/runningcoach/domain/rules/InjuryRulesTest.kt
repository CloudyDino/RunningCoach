package com.runningcoach.domain.rules

import com.runningcoach.domain.Analytics
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.CompletedWorkout
import com.runningcoach.domain.InjuryCalendarReport
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.ProposedChange
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.RuleFixtures.DANIELS
import com.runningcoach.domain.RuleFixtures.D_BANDS
import com.runningcoach.domain.RuleFixtures.SINGLES
import com.runningcoach.domain.RuleFixtures.START
import com.runningcoach.domain.RuleFixtures.afterLeaves
import com.runningcoach.domain.RuleFixtures.easyMi
import com.runningcoach.domain.RuleFixtures.easyMin
import com.runningcoach.domain.RuleFixtures.input
import com.runningcoach.domain.RuleFixtures.longMi
import com.runningcoach.domain.RuleFixtures.mi
import com.runningcoach.domain.RuleFixtures.plan
import com.runningcoach.domain.RuleFixtures.session
import com.runningcoach.domain.RuleFixtures.singlesSession
import com.runningcoach.domain.RuleFixtures.tRep
import com.runningcoach.domain.RuleFixtures.workout
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.TitleDeriver
import com.runningcoach.domain.WellnessRecord
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.Zone
import com.runningcoach.domain.formatShortDate
import com.runningcoach.domain.hasLabel
import com.runningcoach.domain.midSecPerMi
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.LocalDate
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InjuryRulesTest {
    private val report = InjuryReport(START, "sore foot", null)

    private fun hillSprints() =
        RepeatBlock(
            6,
            listOf(
                LeafStep(StepLabels.HILL_SPRINTS, 8, null, null, D_BANDS.r, StepIntensity.ACTIVE),
                LeafStep(StepLabels.WALK_BACK, 90, null, null, D_BANDS.rest, StepIntensity.REST),
            ),
        )

    private fun strides() =
        RepeatBlock(
            6,
            listOf(
                LeafStep(StepLabels.STRIDES, 20, null, null, D_BANDS.r, StepIntensity.ACTIVE),
                LeafStep(StepLabels.WALK_BACK, 60, null, null, D_BANDS.rest, StepIntensity.REST),
            ),
        )

    // Three easy 5 mi runs, a T session on day 1 and an 8 mi long run: well over a 20 mi ceiling.
    private val overCeiling =
        plan(
            listOf(
                workout(1, 0, listOf(easyMi(5.0))),
                workout(2, 1, session(2, tRep())),
                workout(3, 2, listOf(easyMi(5.0))),
                workout(4, 4, listOf(easyMi(5.0))),
                workout(5, 6, listOf(longMi(8.0))),
            ),
        )

    private fun List<Suggestion>.ofRule(id: String) = filter { it.ruleId == id }

    private fun zones(s: Suggestion) = afterLeaves(s).map { WorkoutClassifier.leafZone(it) }

    @Test
    fun `rule 8 turns each quality session in the report week into one easy step of equal planned duration (AC 32)`() {
        val daniels = plan(listOf(workout(1, 1, session(3, tRep())), workout(2, 8, session(3, tRep())), workout(3, 6, listOf(longMi(8.0)))))
        val result = RulesEngine.analyse(input(daniels).copy(injuryReports = listOf(report)))
        val easy = afterLeaves(result.single { it.targetWorkoutId == 1L }).single()

        assertEquals(StepLabels.EASY, easy.label)
        assertEquals(D_BANDS.e, easy.pace)
        assertEquals(StepIntensity.ACTIVE, easy.intensity)
        val planned =
            daniels.workouts
                .first { it.workout.id == 1L }
                .zoneTimeSec.values
                .sum()
        assertEquals(planned, checkNotNull(easy.distanceM) / METERS_PER_MILE * D_BANDS.e.midSecPerMi, 1e-6)
        assertTrue(result.none { it.targetWorkoutId == 2L })

        val singles = plan(listOf(workout(1, 1, singlesSession(4, 8)), workout(3, 6, listOf(easyMin(90, StepLabels.LONG)))), SINGLES)
        val singlesEasy = afterLeaves(RulesEngine.analyse(input(singles).copy(injuryReports = listOf(report))).first()).single()
        assertEquals(
            singles.workouts
                .first()
                .zoneTimeSec.values
                .sum()
                .roundToInt(),
            singlesEasy.durationSec,
        )
    }

    @Test
    fun `rule 8 covers quality sessions from today through report start + 6 days only (AC 32)`() {
        val plan =
            plan(
                listOf(
                    workout(1, 3, session(3, tRep())),
                    workout(2, 5, session(3, tRep())),
                    workout(3, 8, session(3, tRep())),
                    workout(4, 9, session(3, tRep())),
                ),
            )
        // Reported on day 2, so the window runs to day 8; today is day 4, so day 3 has passed and day 9 is outside.
        val late = InjuryReport(START.plusDays(2), "sore calf", null)
        val result = RulesEngine.analyse(input(plan, START.plusDays(4)).copy(injuryReports = listOf(late)))

        assertEquals(listOf(2L, 3L), result.map { it.targetWorkoutId })
    }

    @Test
    fun `rule 8 cuts the first long run from the report on by the method's injury cut, 2 mi or 20 min (AC 33)`() {
        assertEquals(mi(2.0), DANIELS.injuryLongRunCut, 1e-9)
        assertEquals(20.0 * 60, SINGLES.injuryLongRunCut)

        val daniels = plan(listOf(workout(1, 13, listOf(longMi(8.0))), workout(2, 20, listOf(longMi(8.0)))))
        val result = RulesEngine.analyse(input(daniels).copy(injuryReports = listOf(report)))

        assertEquals(listOf(1L), result.map { it.targetWorkoutId })
        assertEquals(mi(8.0) - DANIELS.injuryLongRunCut, afterLeaves(result.single()).sumOf { checkNotNull(it.distanceM) }, 1e-6)

        val singles = plan(listOf(workout(1, 6, listOf(easyMin(90, StepLabels.LONG)))), SINGLES)
        val cut = RulesEngine.analyse(input(singles).copy(injuryReports = listOf(report))).single()
        assertEquals(90 * 60 - SINGLES.injuryLongRunCut.toInt(), afterLeaves(cut).sumOf { checkNotNull(it.durationSec) })
    }

    /** [workouts] after accepting [s]: its target takes the proposed steps and title, as Accept writes them. */
    private fun accept(
        workouts: List<PlanWorkout>,
        s: Suggestion,
    ): List<PlanWorkout> {
        val after = checkNotNull(s.after)
        return workouts.map {
            if (it.id ==
                s.targetWorkoutId
            ) {
                it.copy(name = after.name, description = after.text, doc = WorkoutDoc(checkNotNull(after.steps)))
            } else {
                it
            }
        }
    }

    @Test
    fun `an accepted rule 8 long run cut keeps its derived title and is not cut again on reanalysis (AC 33)`() {
        val workouts = listOf(workout(1, 6, listOf(longMi(8.0))), workout(2, 13, listOf(longMi(8.0))))
        val cut = RulesEngine.analyse(input(plan(workouts)).copy(injuryReports = listOf(report))).single()
        val after = checkNotNull(cut.after)
        val accepted = plan(accept(workouts, cut))

        // The verifier compares a live title with the one its steps derive, so the title carries no marker.
        assertEquals(TitleDeriver.derive(WorkoutDoc(checkNotNull(after.steps)), null, DANIELS.titleStyle), after.name)
        assertTrue(after.name.startsWith("Long Run"), after.name)
        assertEquals(WorkoutKind.LONG, accepted.workouts.first().kind)
        assertTrue(RulesEngine.analyse(input(accepted).copy(injuryReports = listOf(report))).isEmpty())
    }

    @Test
    fun `after cutting a fallback long run, the run that takes over as long is not cut too (AC 33)`() {
        // No long labels: the strictly largest easy run, 6 mi on day 6, is the long run until the cut takes it to 4 mi.
        val workouts = listOf(workout(1, 2, listOf(easyMi(5.0))), workout(2, 4, listOf(easyMi(3.0))), workout(3, 6, listOf(easyMi(6.0))))
        val cut = RulesEngine.analyse(input(plan(workouts)).copy(injuryReports = listOf(report))).single()
        assertEquals(3L, cut.targetWorkoutId)
        val accepted = plan(accept(workouts, cut))

        assertEquals(WorkoutKind.LONG, accepted.workouts.first().kind)
        assertTrue(RulesEngine.analyse(input(accepted).copy(injuryReports = listOf(report))).isEmpty())
    }

    @Test
    fun `a cut marker counts only for its own report, and only on runs from the report's start (AC 33)`() {
        val workouts = listOf(workout(1, 6, listOf(longMi(8.0))))
        val accepted = accept(workouts, RulesEngine.analyse(input(plan(workouts)).copy(injuryReports = listOf(report))).single())

        // The first report is resolved; a new one from day 3 cuts the same run again.
        val second = InjuryReport(START.plusDays(3), "sore knee", null)
        val again = RulesEngine.analyse(input(plan(accepted), START.plusDays(3)).copy(injuryReports = listOf(second))).single()
        assertEquals(1L, again.targetWorkoutId)
        assertEquals(mi(8.0) - 2 * DANIELS.injuryLongRunCut, afterLeaves(again).sumOf { checkNotNull(it.distanceM) }, 1e-6)

        // A run before this report's start that carries the same label (as a cut from an earlier year would) does not
        // block the cut.
        val markedBefore = workout(9, -7, listOf(longMi(6.0), easyMi(1.0, "injury cut march first")))
        val result = RulesEngine.analyse(input(plan(listOf(markedBefore) + workouts)).copy(injuryReports = listOf(report)))
        assertEquals(listOf(1L), result.map { it.targetWorkoutId })
    }

    @Test
    fun `a long run whose easy running cannot lose the whole cut gets an advisory, not a partial edit (AC 33)`() {
        // Only 1, 1.5 or exactly 2 mi of top-level easy running: not enough to take the 2 mi cut from and keep a step.
        val mostlyReps = listOf(easyMi(1.0, StepLabels.LONG), RepeatBlock(3, listOf(easyMi(1.0))))
        val partly = listOf(easyMi(1.5, StepLabels.LONG), RepeatBlock(3, listOf(easyMi(1.0))))
        val exactly = listOf(easyMi(2.0, StepLabels.LONG), RepeatBlock(3, listOf(easyMi(1.0))))

        for (steps in listOf(mostlyReps, partly, exactly)) {
            val s = RulesEngine.analyse(input(plan(listOf(workout(1, 6, steps)))).copy(injuryReports = listOf(report))).single()
            assertNull(s.targetWorkoutId)
            assertFalse(s.writable)
            assertTrue("2.0 mi" in s.reason && formatShortDate(START.plusDays(6)) in s.reason, s.reason)
            assertNotNull(s.proposedValue)
        }
    }

    @Test
    fun `an unread first long run gets the cut as an advisory instead of being skipped (AC 33)`() {
        val unread = workout(1, 6, emptyList(), "Long run").copy(description = "8 miles easy", doc = null)
        val s = RulesEngine.analyse(input(plan(listOf(unread))).copy(injuryReports = listOf(report))).single()

        assertEquals(RuleIds.rule(8), s.ruleId)
        assertNull(s.targetWorkoutId)
        assertFalse(s.writable)
        assertTrue("2.0 mi" in s.reason && formatShortDate(START.plusDays(6)) in s.reason, s.reason)
    }

    @Test
    fun `rule 8 cuts the first long run on or after today when the report started earlier (AC 33)`() {
        val daniels =
            plan(listOf(workout(1, 1, listOf(longMi(8.0))), workout(2, 6, listOf(longMi(8.0))), workout(3, 13, listOf(longMi(8.0)))))
        val result = RulesEngine.analyse(input(daniels, START.plusDays(3)).copy(injuryReports = listOf(report)))

        assertEquals(listOf(2L), result.map { it.targetWorkoutId })
    }

    @Test
    fun `rule 8 drops hill sprints and hill-only repeat blocks in the report week and keeps strides (AC 34)`() {
        val hillLeaf = LeafStep(StepLabels.HILL_SPRINT, 8, null, null, D_BANDS.r, StepIntensity.ACTIVE)
        val plan =
            plan(
                listOf(
                    workout(1, 2, listOf(easyMi(4.0), hillLeaf, hillSprints(), strides())),
                    workout(2, 10, listOf(easyMi(4.0), hillSprints())),
                ),
            )
        val s = RulesEngine.analyse(input(plan).copy(injuryReports = listOf(report))).single()

        assertEquals(1L, s.targetWorkoutId)
        assertTrue(Zone.HILL !in zones(s))
        assertEquals(6, afterLeaves(s).count { it.hasLabel(StepLabels.STRIDES) })
        assertEquals(listOf(strides()), checkNotNull(s.after?.steps).filterIsInstance<RepeatBlock>())
    }

    @Test
    fun `rule 8 names its change on each edit, easy running for a session, the cut for the long run, else dropped hills`() {
        val hillLeaf = LeafStep(StepLabels.HILL_SPRINT, 8, null, null, D_BANDS.r, StepIntensity.ACTIVE)
        val plan =
            plan(
                listOf(
                    workout(1, 1, session(3, tRep())),
                    workout(2, 2, listOf(easyMi(4.0), hillLeaf)),
                    workout(3, 6, listOf(longMi(8.0))),
                ),
            )

        val changes = RulesEngine.analyse(input(plan).copy(injuryReports = listOf(report))).associate { it.targetWorkoutId to it.change }

        assertEquals<Map<Long?, ProposedChange?>>(
            mapOf(1L to ProposedChange.RUN_EASY, 2L to ProposedChange.DROP_HILLS, 3L to ProposedChange.SHORTEN),
            changes,
        )
    }

    @Test
    fun `a recent wellness injury score of 2 or more gives one untargeted confirm advisory beside other rules (AC 35)`() {
        val wellness =
            listOf(
                WellnessRecord(START.minusDays(10).toKotlinLocalDate(), mapOf("injury" to 1.0)),
                WellnessRecord(START.minusDays(3).toKotlinLocalDate(), mapOf("injury" to 2.0)),
            )
        val result = RulesEngine.analyse(input(overCeiling).copy(wellness = wellness, volumeCeiling = mi(20.0)))
        val confirm = result.ofRule(RuleIds.INJURY_CONFIRM)

        assertEquals(1, confirm.size)
        assertNull(confirm.single().targetWorkoutId)
        assertTrue(result.ofRule(RuleIds.rule(1)).isNotEmpty())

        // A later record without an injury score does not hide it; one dated today − 4 days is too old.
        val masked = wellness + WellnessRecord(START.minusDays(1).toKotlinLocalDate(), mapOf("hrv" to 61.0))
        assertEquals(1, RulesEngine.analyse(input(overCeiling).copy(wellness = masked)).ofRule(RuleIds.INJURY_CONFIRM).size)
        val stale = listOf(WellnessRecord(START.minusDays(4).toKotlinLocalDate(), mapOf("injury" to 3.0)))
        assertTrue(RulesEngine.analyse(input(overCeiling).copy(wellness = stale)).ofRule(RuleIds.INJURY_CONFIRM).isEmpty())
    }

    @Test
    fun `an old injury score followed by recent scores of 1 gives no confirm (AC 36)`() {
        val wellness =
            listOf(
                WellnessRecord(START.minusWeeks(10).toKotlinLocalDate(), mapOf("injury" to 3.0)),
                WellnessRecord(START.minusDays(2).toKotlinLocalDate(), mapOf("injury" to 1.0)),
                WellnessRecord(START.minusDays(1).toKotlinLocalDate(), mapOf("injury" to 1.0)),
            )

        assertTrue(RulesEngine.analyse(input(overCeiling).copy(wellness = wellness)).ofRule(RuleIds.INJURY_CONFIRM).isEmpty())
    }

    @Test
    fun `wellness without an injury score gives no injury suggestion (AC 37)`() {
        val plan = plan(listOf(workout(1, 0, listOf(easyMi(4.0), hillSprints())), workout(2, 7, listOf(easyMi(4.0), hillSprints()))))
        val noInjury =
            input(plan, START.plusDays(2)).copy(
                wellness =
                    listOf(
                        WellnessRecord(START.plusDays(1).toKotlinLocalDate(), mapOf("hrv" to 55.0)),
                        WellnessRecord(START.plusDays(2).toKotlinLocalDate(), emptyMap()),
                    ),
                completedWorkouts = listOf(CompletedWorkout(1, START)),
            )
        val injuryRules = setOf(RuleIds.INJURY_CONFIRM, RuleIds.rule(7), RuleIds.rule(8))

        assertTrue(RulesEngine.analyse(noInjury).none { it.ruleId in injuryRules })
        assertTrue(RulesEngine.analyse(noInjury.copy(wellness = emptyList())).none { it.ruleId in injuryRules })
    }

    @Test
    fun `an injury score of 2 the day after completed hill sprints drops hills from future workouts, keeping strides (AC 60)`() {
        val plan =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(4.0), hillSprints())),
                    workout(2, 7, listOf(easyMi(4.0), hillSprints(), strides())),
                    workout(3, 10, listOf(easyMi(4.0))),
                    workout(4, 14, listOf(easyMi(4.0), hillSprints())),
                    workout(5, 21, listOf(easyMi(4.0), hillSprints())),
                ),
            )

        fun rule7(
            score: Double,
            today: LocalDate = START.plusDays(2),
        ) = RulesEngine
            .analyse(
                input(plan, today).copy(
                    wellness = listOf(WellnessRecord(START.plusDays(1).toKotlinLocalDate(), mapOf("injury" to score))),
                    completedWorkouts = listOf(CompletedWorkout(1, START)),
                ),
            ).ofRule(RuleIds.rule(7))

        val dropped = rule7(2.0)

        assertEquals(listOf(2L, 4L, 5L), dropped.map { it.targetWorkoutId })
        dropped.forEach { assertTrue(Zone.HILL !in zones(it)) }
        assertEquals(6, afterLeaves(dropped.first()).count { it.hasLabel(StepLabels.STRIDES) })
        assertTrue(rule7(1.0).isEmpty())

        // The hill workout counts for 14 days after it is completed, not 15.
        assertEquals(listOf(4L, 5L), rule7(2.0, START.plusDays(14)).map { it.targetWorkoutId })
        assertTrue(rule7(2.0, START.plusDays(15)).isEmpty())
    }

    @Test
    fun `a report stays active until resolved, after which other rules return (AC 68)`() {
        val base = input(overCeiling).copy(volumeCeiling = mi(20.0))
        val active = RulesEngine.analyse(base.copy(injuryReports = listOf(report)))
        val resolved = RulesEngine.analyse(base.copy(injuryReports = listOf(report.copy(resolvedOn = START.toKotlinLocalDate()))))

        assertTrue(active.isNotEmpty() && active.all { it.ruleId == RuleIds.rule(8) })
        assertTrue(resolved.ofRule(RuleIds.rule(1)).isNotEmpty())
        assertTrue(resolved.ofRule(RuleIds.rule(8)).isEmpty())
    }

    @Test
    fun `an app injury marker stays active with normal availability and resolving today ends it`() {
        val base = input(overCeiling).copy(volumeCeiling = mi(20.0))
        val activeId = InjuryCalendarReport.activeId("report-1")
        val active =
            CalendarSpan(
                70,
                SpanKind.INJURED,
                START.minusDays(1).toKotlinLocalDate(),
                START.minusDays(1).toKotlinLocalDate(),
                "Calf strain",
                "sore calf",
                Availability.NORMAL,
                externalId = activeId,
            )
        val resolved =
            active.copy(
                externalId = InjuryCalendarReport.resolvedId(activeId, START.toKotlinLocalDate()),
            )

        assertTrue(RulesEngine.analyse(base.copy(calendarSpans = listOf(active))).all { it.ruleId == RuleIds.rule(8) })
        assertNull(RulesEngine.activeInjury(base.copy(calendarSpans = listOf(resolved))))
        assertTrue(RulesEngine.analyse(base.copy(calendarSpans = listOf(resolved))).ofRule(RuleIds.rule(1)).isNotEmpty())
        assertTrue(Analytics.recentInjury(emptyList(), listOf(resolved), START.toKotlinLocalDate()))
    }

    @ParameterizedTest(name = "{0} ending {1} days before today")
    @CsvSource("INJURED, 1", "SICK, 1", "INJURED, 15", "SICK, 15")
    fun `an INJURED or SICK span that has ended behaves as a report resolved on its last day and gives no rule 8 (§0b AC 33, 34)`(
        kind: SpanKind,
        daysAgo: Long,
    ) {
        // Ending yesterday, inside the rule 8 window, or 15 days ago, before it.
        val base = input(overCeiling).copy(volumeCeiling = mi(20.0))
        val first = START.minusDays(daysAgo + 2)
        val last = START.minusDays(daysAgo)
        val span = CalendarSpan(70, kind, first, last, "Calf strain", null)

        val fromSpan = RulesEngine.analyse(base.copy(calendarSpans = listOf(span)))

        assertEquals(RulesEngine.analyse(base.copy(injuryReports = listOf(InjuryReport(first, "calf", last)))), fromSpan)
        assertEquals(RulesEngine.analyse(base), fromSpan)
        assertTrue(fromSpan.ofRule(RuleIds.rule(1)).isNotEmpty())
        assertTrue(fromSpan.ofRule(RuleIds.rule(8)).isEmpty())
    }

    @Test
    fun `a long run advisory driven by a calendar span names the calendar and otherwise reads as the report's (§0b AC 32)`() {
        val steps = listOf(easyMi(1.5, StepLabels.LONG), RepeatBlock(3, listOf(easyMi(1.0))))
        val longRun = input(plan(listOf(workout(1, 6, steps))))
        val injured = CalendarSpan(70, SpanKind.INJURED, START, START.plusDays(3), "Calf strain", null)

        val fromReport = RulesEngine.analyse(longRun.copy(injuryReports = listOf(report))).single()
        val fromSpan = RulesEngine.analyse(longRun.copy(calendarSpans = listOf(injured))).single()

        assertNull(fromSpan.targetWorkoutId)
        assertEquals(fromReport.reason + " (from your intervals.icu calendar)", fromSpan.reason)
    }
}
