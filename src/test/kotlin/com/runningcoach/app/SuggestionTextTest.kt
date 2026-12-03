package com.runningcoach.app

import com.runningcoach.domain.RuleFixtures
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.WorkoutSnapshot
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SuggestionTextTest {
    // Monday 1 March 2027; the week's days follow.
    private val monday = LocalDate.of(2027, 3, 1)
    private val before = WorkoutSnapshot("Easy 4.5 mi", null, "- 4.5mi 8:50/mi-9:40/mi Pace easy")
    private val after = WorkoutSnapshot("Easy 3.4 mi", null, "- 3.4mi 8:50/mi-9:40/mi Pace easy")

    private fun suggestion(
        before: WorkoutSnapshot? = null,
        after: WorkoutSnapshot? = null,
        current: String? = null,
        proposed: String? = null,
    ) = Suggestion(
        "R4",
        "Too much threshold this week. Cut a rep.",
        "Synthetic citation",
        12,
        LocalDate.of(2027, 3, 4),
        null,
        true,
        before,
        after,
        current,
        proposed,
        "fp",
    )

    /** An edit by rule [n] of the [kind] workout [daysIn] days into the week, to [afterVolume]. */
    private fun edit(
        n: Int,
        kind: WorkoutKind,
        daysIn: Long,
        afterVolume: String = "3.4 mi",
        to: WorkoutSnapshot = after,
    ) = suggestion(before, to).copy(
        ruleId = RuleIds.rule(n),
        targetDate = monday.plusDays(daysIn),
        targetKind = kind,
        afterVolume = afterVolume,
    )

    @Test
    fun `AC 117 a workout edit's title is a verb, the weekday, the workout kind and the key change, by rule`() {
        val session = WorkoutSnapshot("2 × 12 min T", null, "2x\n- T 12m")

        assertEquals("Trim Tuesday's easy run to 3.4 mi", suggestionTitle(edit(1, WorkoutKind.EASY, 1)))
        assertEquals("Ease Wednesday's easy run to 3.4 mi", suggestionTitle(edit(0, WorkoutKind.EASY, 2)))
        assertEquals("Shorten Sunday's long run to 9.0 mi", suggestionTitle(edit(2, WorkoutKind.LONG, 6, "9.0 mi")))
        assertEquals("Ease Thursday's session to 2 × 12 min T", suggestionTitle(edit(3, WorkoutKind.QUALITY, 3, to = session)))
        assertEquals("Run Thursday's session at T pace", suggestionTitle(edit(4, WorkoutKind.QUALITY, 3)))
        assertEquals("Run Thursday's session easy", suggestionTitle(edit(6, WorkoutKind.QUALITY, 3)))
        assertEquals("Drop the hill sprints from Friday's easy run", suggestionTitle(edit(7, WorkoutKind.EASY, 4)))
        assertEquals("Run Thursday's session easy", suggestionTitle(edit(8, WorkoutKind.QUALITY, 3)))
        assertEquals("Shorten Sunday's long run to 7.0 mi", suggestionTitle(edit(8, WorkoutKind.LONG, 6, "7.0 mi")))
    }

    @Test
    fun `AC 117 without a target date the title omits the weekday, and without an edit it is the value change or the reason`() {
        assertEquals("Trim the easy run to 3.4 mi", suggestionTitle(edit(1, WorkoutKind.EASY, 1).copy(targetDate = null)))
        assertEquals("40 → 36", suggestionTitle(suggestion(current = "40", proposed = "36")))
        assertEquals("Too much threshold this week", suggestionTitle(suggestion()))
    }

    @Test
    fun `AC 117 the engine's rule 1 cut is titled with its weekday, kind and the volume its reason names`() {
        val plan =
            RuleFixtures.plan(
                listOf(
                    RuleFixtures.workout(1, 1, listOf(RuleFixtures.easyMi(6.0))),
                    RuleFixtures.workout(2, 3, listOf(RuleFixtures.easyMi(6.0))),
                    RuleFixtures.workout(3, 6, listOf(RuleFixtures.longMi(8.0))),
                ),
            )
        val cut =
            RulesEngine
                .analyse(RuleFixtures.input(plan).copy(volumeCeiling = RuleFixtures.mi(16.0)))
                .first { it.ruleId == RuleIds.rule(1) && it.targetWorkoutId == 1L }

        val volume = checkNotNull(cut.afterVolume)
        assertEquals(WorkoutKind.EASY, cut.targetKind)
        assertEquals("Trim Tuesday's easy run to $volume", suggestionTitle(cut))
        assertTrue("this one to $volume." in cut.reason, cut.reason)
    }

    @Test
    fun `AC 120 the category tag comes from the rule and the meta line names the rule, the date and advisory cards`() {
        assertEquals(
            listOf("Layoff", "Volume", "Long run", "Quality", "Quality", "Volume", "Quality", "Injury", "Injury"),
            (0..8).map { categoryTag(suggestion().copy(ruleId = RuleIds.rule(it))) },
        )
        assertEquals("Injury", categoryTag(suggestion().copy(ruleId = RuleIds.INJURY_CONFIRM)))
        assertEquals("Threshold", categoryTag(suggestion().copy(ruleId = RuleIds.THRESHOLD)))

        val thursday = suggestion().copy(ruleId = RuleIds.rule(3), targetDate = LocalDate.of(2026, 12, 10))
        assertEquals("§6 rule 3 · Thu 10 Dec", metaLine(thursday))
        assertEquals("§6 rule 3 · Thu 10 Dec · advisory", metaLine(thursday.copy(writable = false)))
        assertEquals("threshold · advisory", metaLine(suggestion().copy(ruleId = RuleIds.THRESHOLD, targetDate = null, writable = false)))
    }

    @Test
    fun `a value change shows a dash for a missing side and the AI prompt carries the rule, workouts and change`() {
        assertEquals("– → 36", valueChange(suggestion(proposed = "36")))
        val prompt = aiPrompt(suggestion(after = WorkoutSnapshot("Easy", null, "- 5mi"), proposed = "36"))
        assertTrue("Rule: R4" in prompt)
        assertTrue("Workout date: 2027-03-04" in prompt)
        assertTrue("Proposed workout:\nEasy\n- 5mi" in prompt)
        assertTrue("Change: – → 36" in prompt)
    }
}
