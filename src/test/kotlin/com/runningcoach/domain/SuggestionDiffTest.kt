package com.runningcoach.domain

import com.runningcoach.domain.RuleFixtures.easyMi
import com.runningcoach.domain.RuleFixtures.input
import com.runningcoach.domain.RuleFixtures.longMi
import com.runningcoach.domain.RuleFixtures.mi
import com.runningcoach.domain.RuleFixtures.plan
import com.runningcoach.domain.RuleFixtures.workout
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SuggestionDiffTest {
    private val before =
        """
        Easy 4.5 mi + strides
        - 4.5mi 8:50/mi-9:40/mi Pace easy

        6x
        - strides 20s
        """.trimIndent()

    @Test
    fun `AC 118 unchanged lines are unflagged and a changed line marks only the characters that differ`() {
        val after = before.replace("4.5", "3.4")

        val diff = diffLines(before, after)

        val same = diff.filter { it.change == Change.SAME }
        assertEquals(listOf("", "6x", "- strides 20s"), same.map { it.text })
        assertTrue(same.all { it.spans.isEmpty() })
        val changed = diff.filter { it.change != Change.SAME }
        // "Easy " and "- " lead each changed line, so only the volume differs.
        assertEquals(
            listOf(
                DiffLine("Easy 4.5 mi + strides", Change.REMOVED, listOf(5..7)),
                DiffLine("- 4.5mi 8:50/mi-9:40/mi Pace easy", Change.REMOVED, listOf(2..4)),
                DiffLine("Easy 3.4 mi + strides", Change.ADDED, listOf(5..7)),
                DiffLine("- 3.4mi 8:50/mi-9:40/mi Pace easy", Change.ADDED, listOf(2..4)),
            ),
            changed,
        )
    }

    @Test
    fun `AC 118 identical texts have no highlights, and a line with no counterpart is marked whole`() {
        assertTrue(diffLines(before, before).all { it.change == Change.SAME && it.spans.isEmpty() })

        val added = diffLines("a\nb", "a\nb\n- jog 60s").single { it.change != Change.SAME }
        assertEquals(DiffLine("- jog 60s", Change.ADDED, listOf(0..8)), added)
        // An insertion inside a line removes nothing, so the old line has no span.
        val (old, new) = diffLines("- 4mi easy", "- 4mi easy strides")
        assertEquals(emptyList(), old.spans)
        assertEquals(listOf(10..17), new.spans)
    }

    @Test
    fun `AC 119 neither pane shows the default intensity token or the incomplete-step marker`() {
        val after =
            listOf(
                "Easy 3.4 mi",
                "- easy 3.4mi 8:50/mi-9:40/mi Pace intensity=active",
                "- walk back $INCOMPLETE_STEP",
                "- jog 60s intensity=rest",
            ).joinToString("\n")

        val diff = diffLines(before, after)

        assertTrue(diff.none { "intensity=active" in it.text || INCOMPLETE_STEP in it.text }, "$diff")
        assertTrue(diff.any { it.text == "- walk back" })
        // Other intensities say something and stay.
        assertTrue(diff.any { it.text == "- jog 60s intensity=rest" })
    }

    @Test
    fun `AC 119 a step the encoder cannot write is previewed as its original line, unchanged in the diff`() {
        // Drills with a time and no pace: a step, but one the encoder refuses, so the run's edit is advisory.
        val drills = LeafStep("drills", 30, null, null, null, StepIntensity.ACTIVE)
        val steps = listOf(easyMi(6.0), RepeatBlock(4, listOf(drills)))
        val description = "${WorkoutEncoder.encodeLeaf(easyMi(6.0))}\n\n4x\n- drills 30s"
        val analysed =
            plan(
                listOf(
                    workout(1, 0, steps).copy(description = description),
                    workout(2, 2, listOf(easyMi(6.0))),
                    workout(3, 6, listOf(longMi(8.0))),
                ),
            )

        val cut =
            RulesEngine
                .analyse(input(analysed).copy(volumeCeiling = mi(16.0)))
                .single { it.ruleId == RuleIds.rule(1) && it.targetWorkoutId == 1L }
        val diff = cut.diff()

        assertFalse(cut.writable)
        val proposed = checkNotNull(cut.after).text
        assertTrue("4x\n- drills 30s" in proposed, proposed)
        assertFalse(INCOMPLETE_STEP in proposed, proposed)
        assertEquals(Change.SAME, diff.single { it.text == "- drills 30s" }.change)
        assertTrue(diff.none { "intensity=active" in it.text || INCOMPLETE_STEP in it.text }, "$diff")
    }
}
