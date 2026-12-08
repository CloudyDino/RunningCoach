package com.runningcoach.domain

import com.runningcoach.domain.RuleFixtures.SINGLES
import com.runningcoach.domain.RuleFixtures.afterLeaves
import com.runningcoach.domain.RuleFixtures.easyMi
import com.runningcoach.domain.RuleFixtures.easyMin
import com.runningcoach.domain.RuleFixtures.input
import com.runningcoach.domain.RuleFixtures.limitedDays
import com.runningcoach.domain.RuleFixtures.longMi
import com.runningcoach.domain.RuleFixtures.mi
import com.runningcoach.domain.RuleFixtures.plan
import com.runningcoach.domain.RuleFixtures.workout
import com.runningcoach.testing.afterLeaves
import com.runningcoach.testing.weekEdits
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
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

        // A limited day trims the run on its own, a single-workout edit with its own diff.
        val cut =
            RulesEngine
                .analyse(input(analysed).copy(calendarSpans = listOf(limitedDays(0))))
                .single { it.ruleId == RuleIds.LIMITED && it.targetWorkoutId == 1L }
        val diff = cut.diff()

        assertFalse(cut.writable)
        val proposed = checkNotNull(cut.after).text
        assertTrue("4x\n- drills 30s" in proposed, proposed)
        assertFalse(INCOMPLETE_STEP in proposed, proposed)
        assertEquals(Change.SAME, diff.single { it.text == "- drills 30s" }.change)
        assertTrue(diff.none { "intensity=active" in it.text || INCOMPLETE_STEP in it.text }, "$diff")
    }

    @Test
    fun `AC 118 removed lines with no counterpart are marked whole, and a 2-for-1 change pairs the first lines`() {
        val dropped = diffLines("x\n6x\n- strides 20s\n- walk back 60s", "x")

        assertEquals(listOf("6x", "- strides 20s", "- walk back 60s"), dropped.filter { it.change == Change.REMOVED }.map { it.text })
        assertTrue(dropped.filter { it.change == Change.REMOVED }.all { it.spans == listOf(it.text.indices) }, "$dropped")

        val (first, second, added) = diffLines("- easy 4mi\n- jog 60s", "- easy 3mi")
        assertEquals(DiffLine("- easy 4mi", Change.REMOVED, listOf(7..7)), first)
        assertEquals(DiffLine("- jog 60s", Change.REMOVED, listOf(0..8)), second)
        assertEquals(DiffLine("- easy 3mi", Change.ADDED, listOf(7..7)), added)
    }

    private val stridesBlock =
        RepeatBlock(
            6,
            listOf(
                LeafStep(StepLabels.STRIDES, 20, null, null, null, StepIntensity.ACTIVE),
                LeafStep("walk back", 60, null, null, null, StepIntensity.REST),
            ),
        )

    private val stridesRun = listOf(easyMi(6.0), stridesBlock)

    /**
     * A limited day's trim of Tuesday's 6 mi easy run with strides, a single-workout edit, titled as the app titles it,
     * whose description, as another tool wrote it, is [description].
     */
    private fun stridesCut(description: String?): Suggestion {
        val analysed =
            plan(
                listOf(
                    workout(1, 1, stridesRun, TitleDeriver.derive(WorkoutDoc(stridesRun), null, DanielsMethod().titleStyle))
                        .copy(description = description),
                    workout(2, 3, listOf(easyMi(6.0))),
                    workout(3, 6, listOf(longMi(8.0))),
                ),
            )
        return RulesEngine
            .analyse(input(analysed).copy(calendarSpans = listOf(limitedDays(1))))
            .single { it.ruleId == RuleIds.LIMITED && it.targetWorkoutId == 1L }
    }

    /** Every highlighted span of [diff], as text. */
    private fun highlighted(diff: List<DiffLine>) = diff.flatMap { line -> line.spans.map { line.text.substring(it) } }

    @ParameterizedTest
    @ValueSource(
        strings = [
            // Lines up with the steps, in another tool's word order.
            "- 6mi 8:50-9:40/mi Pace easy\n\n6x\n- 20s strides\n- 60s walk back",
            // Does not line up: the strides are one line.
            "- 6mi 8:50-9:40/mi Pace easy\n- 6x 20s strides",
        ],
    )
    fun `COORD-1 both panes are rendered alike, so an easy-run trim highlights only the distance and the strides stay plain`(
        description: String,
    ) {
        val cut = stridesCut(description)
        val diff = cut.diff()

        assertTrue(highlighted(diff).all { Regex("""[\d.]+""").matches(it) }, "${highlighted(diff)} in $diff")
        assertTrue(highlighted(diff).isNotEmpty(), "$diff")
        val strides =
            diff.filter {
                "strides" in it.text.lowercase() &&
                    !it.text.startsWith("Easy") ||
                    "walk back" in it.text ||
                    it.text == "6x"
            }
        assertTrue(strides.isNotEmpty() && strides.all { it.change == Change.SAME && it.spans.isEmpty() }, "$diff")
        // Display only: the workout is still compared as read and the preview keeps its own lines.
        assertEquals(description, checkNotNull(cut.before).text)
    }

    @Test
    fun `COR-3 an advisory edit's fingerprint hashes the proposed steps with unwritable steps marked, not the preview`() {
        val withDescription = stridesCut("- 6mi 8:50-9:40/mi Pace easy\n\n6x\n- 20s strides\n- 60s walk back")
        val withoutDescription = stridesCut(null)

        assertFalse(withDescription.writable)
        // The preview shows the step the encoder cannot write as its own line, the other as the marker.
        assertTrue("- 60s walk back" in checkNotNull(withDescription.after).text)
        assertTrue(INCOMPLETE_STEP in checkNotNull(withoutDescription.after).text)
        val marked =
            WorkoutEncoder.encode(listOf(afterLeaves(withDescription).first())) +
                "\n\n6x\n- strides 20s intensity=active\n- walk back $INCOMPLETE_STEP"
        assertEquals(marked, checkNotNull(withoutDescription.after).text)
        assertEquals(withoutDescription.fingerprint, withDescription.fingerprint)
    }

    @Test
    fun `COORD-2 a trim is rounded down to a tenth of a mile, so the text and the title agree and the week stays within the rule`() {
        val analysed =
            plan(
                listOf(
                    workout(1, 1, listOf(easyMi(6.3))),
                    workout(2, 3, listOf(easyMi(5.7))),
                    workout(3, 6, listOf(longMi(8.0))),
                ),
            )
        val cuts = RulesEngine.analyse(input(analysed).copy(volumeCeiling = mi(16.0))).weekEdits()

        // The long run is cut to its share of the week, and the easy runs share the rest.
        assertEquals(listOf(1L, 2L, 3L), cuts.map { it.workoutId })
        for (cut in cuts) {
            val miles = checkNotNull(cut.afterLeaves().single().distanceM) / METERS_PER_MILE
            assertEquals(Math.round(miles * 10) / 10.0, miles, 1e-9, "$miles")
            assertEquals(miles, cut.volumeAfter / METERS_PER_MILE, 1e-9)
            assertTrue(" ${formatDecimal(miles)}mi " in cut.after.text, cut.after.text)
            assertTrue(cut.after.name.contains(formatDecimal(miles)), cut.after.name)
        }
        val week = cuts.sumOf { it.volumeAfter / METERS_PER_MILE }
        assertTrue(week <= 16.0 + 1e-9, "$week")
    }

    @Test
    fun `COORD-2 a Singles trim is rounded down to whole minutes`() {
        val cut =
            RulesEngine
                .analyse(
                    input(
                        plan(
                            listOf(
                                workout(1, 1, listOf(easyMin(53))),
                                workout(2, 3, listOf(easyMin(47))),
                                workout(3, 6, listOf(easyMin(80, StepLabels.LONG))),
                            ),
                            SINGLES,
                        ),
                    ).copy(volumeCeiling = 150 * 60.0),
                ).weekEdits()
                .single { it.workoutId == 1L }

        val seconds = checkNotNull(cut.afterLeaves().single().durationSec)
        assertEquals(0, seconds % 60, "$seconds")
        assertTrue(seconds < 53 * 60)
    }

    @Test
    fun `COORD-3 a shown amount is the encoder's with a whole distance given one decimal, display only`() {
        assertEquals("4.0mi", WorkoutEncoder.shownAmount(easyMi(4.0)))
        assertEquals("3.6mi", WorkoutEncoder.shownAmount(easyMi(3.6)))
        assertEquals("2.33mi", WorkoutEncoder.shownAmount(easyMi(2.33)))
        assertEquals("8.0km", WorkoutEncoder.shownAmount(easyMi(1.0).copy(distanceM = 8000.0, distanceUnit = DistanceUnit.KM)))
        assertEquals("45m", WorkoutEncoder.shownAmount(easyMin(45)))
        assertEquals("90s", WorkoutEncoder.shownAmount(easyMin(1).copy(durationSec = 90)))
        assertEquals("4mi", WorkoutEncoder.amount(easyMi(4.0)))
    }

    @Test
    fun `COORD-3 both panes show every amount in one format, whatever amount text the description has`() {
        val line = WorkoutEncoder.encodeLeaf(easyMi(4.0))
        val runs =
            listOf(
                workout(1, 1, listOf(easyMi(4.0))).copy(description = line),
                workout(2, 2, listOf(easyMi(4.0))).copy(description = line.replace(" 4mi ", " 4.0mi ")),
                // No description: both panes are the steps as the encoder writes them.
                workout(3, 3, listOf(easyMi(4.0))).copy(description = null),
                workout(4, 6, listOf(longMi(8.0))),
            )
        // Each easy run is on a day limited to 3 mi, so each is trimmed on its own to a whole 3 mi.
        val cuts =
            RulesEngine
                .analyse(input(plan(runs)).copy(calendarSpans = listOf(limitedDays(1, 3))))
                .filter { it.ruleId == RuleIds.LIMITED && it.targetWorkoutId != null }

        assertEquals(listOf(1L, 2L, 3L), cuts.map { it.targetWorkoutId })
        val nowSteps = cuts.map { checkNotNull(it.before).shown.lines().drop(1) }
        val proposedSteps = cuts.map { checkNotNull(it.after).shown.lines().drop(1) }
        assertTrue(nowSteps.all { it == listOf(line.replace(" 4mi ", " 4.0mi ")) }, "$nowSteps")
        assertTrue(proposedSteps.all { it == listOf(line.replace(" 4mi ", " 3.0mi ")) }, "$proposedSteps")
        // The step lines differ in the amount's one digit only, in every card.
        val stepSpans = cuts.map { cut -> highlighted(cut.diff().filter { it.text.startsWith("- ") }) }
        assertEquals(List(3) { listOf("4", "3") }, stepSpans)
        // Display only: the workout as read and the text Accept writes keep the encoder's amounts.
        assertEquals(line, checkNotNull(cuts[0].before).text)
        assertTrue(" 3mi " in checkNotNull(cuts[0].after).text, cuts[0].after?.text)
    }
}
