package com.runningcoach.ui

import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.ProposedChange
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.Rule
import com.runningcoach.domain.RuleFixtures
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.formatShortDate
import com.runningcoach.testing.afterLeaves
import com.runningcoach.testing.syntheticSuggestion
import com.runningcoach.testing.weekEdits
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The suggestion title, category tag and meta line the card and the dashboard preview share (SPEC AC 117, 120). */
class SuggestionTitleTest {
    // Monday 1 March 2027; the week's days follow.
    private val monday = LocalDate.of(2027, 3, 1)
    private val before = WorkoutSnapshot("Easy 4.5 mi", null, "- 4.5mi 8:50/mi-9:40/mi Pace easy")
    private val after = WorkoutSnapshot("Easy 3.4 mi", null, "- 3.4mi 8:50/mi-9:40/mi Pace easy")

    private fun suggestion(
        before: WorkoutSnapshot? = null,
        after: WorkoutSnapshot? = null,
        current: String? = null,
        proposed: String? = null,
    ) = syntheticSuggestion(
        reason = "Too much threshold this week. Cut a rep.",
        before = before,
        after = after,
        currentValue = current,
        proposedValue = proposed,
    )

    /** An edit making [change] to the [kind] workout [daysIn] days into the week, to [miles]. */
    private fun edit(
        change: ProposedChange?,
        kind: WorkoutKind,
        daysIn: Long,
        miles: Double = 3.4,
        to: WorkoutSnapshot = after,
    ) = suggestion(before, to).copy(
        targetDate = monday.plusDays(daysIn).toKotlinLocalDate(),
        targetKind = kind,
        afterVolume = miles * METERS_PER_MILE,
        volumeUnit = VolumeUnit.DISTANCE_M,
        change = change,
    )

    /** An edit by rule [n], making the change its rule table entry names. */
    private fun ruleEdit(
        n: Int,
        kind: WorkoutKind,
        daysIn: Long,
        miles: Double = 3.4,
        to: WorkoutSnapshot = after,
    ) = edit(Rule.of(RuleIds.rule(n))?.change, kind, daysIn, miles, to).copy(ruleId = RuleIds.rule(n))

    private fun title(s: Suggestion) = cardTitle(s, Units.MILES)

    @Test
    fun `AC 117 a workout edit's title is a verb, the weekday, the workout kind and the key change, by the change made`() {
        val session = WorkoutSnapshot("2 × 12 min T", null, "2x\n- T 12m")

        assertEquals("Trim Tuesday's easy run to 3.4 mi", title(ruleEdit(1, WorkoutKind.EASY, 1)))
        assertEquals("Ease Wednesday's easy run to 3.4 mi", title(ruleEdit(0, WorkoutKind.EASY, 2)))
        assertEquals("Shorten Sunday's long run to 9.0 mi", title(ruleEdit(2, WorkoutKind.LONG, 6, 9.0)))
        assertEquals("Ease Thursday's session to 2 × 12 min T", title(ruleEdit(3, WorkoutKind.QUALITY, 3, to = session)))
        assertEquals("Run Thursday's session at T pace", title(ruleEdit(4, WorkoutKind.QUALITY, 3)))
        assertEquals("Run Thursday's session easy", title(ruleEdit(6, WorkoutKind.QUALITY, 3)))
        assertEquals("Drop the hill sprints from Friday's easy run", title(ruleEdit(7, WorkoutKind.EASY, 4)))
        // Rule 8 names on each draft the change it made (InjuryRulesTest).
        assertEquals("Run Thursday's session easy", title(edit(ProposedChange.RUN_EASY, WorkoutKind.QUALITY, 3)))
        assertEquals("Shorten Sunday's long run to 7.0 mi", title(edit(ProposedChange.SHORTEN, WorkoutKind.LONG, 6, 7.0)))
        assertEquals("Change Sunday's long run to Easy 3.4 mi", title(edit(null, WorkoutKind.LONG, 6)))
    }

    @Test
    fun `AC 117 the title's volume is in the user's display units, a time plan's in minutes`() {
        assertEquals("Trim Tuesday's easy run to 5.5 km", cardTitle(ruleEdit(1, WorkoutKind.EASY, 1), Units.KILOMETRES))
        val minutes = ruleEdit(1, WorkoutKind.EASY, 1).copy(afterVolume = 35 * 60.0, volumeUnit = VolumeUnit.TIME_SEC)
        assertEquals("Trim Tuesday's easy run to 35 min", cardTitle(minutes, Units.KILOMETRES))
    }

    @Test
    fun `AC 117 without a target date the title omits the weekday, and without an edit it is the value change or the reason`() {
        assertEquals("Trim the easy run to 3.4 mi", title(ruleEdit(1, WorkoutKind.EASY, 1).copy(targetDate = null)))
        assertEquals("40 → 36", title(suggestion(current = "40", proposed = "36")))
        assertEquals("Too much threshold this week", title(suggestion()))
    }

    @Test
    fun `AC 117 the engine's rule 1 week card is titled by its week, and each row names the volume its workout's text writes`() {
        val plan =
            RuleFixtures.plan(
                listOf(
                    RuleFixtures.workout(1, 1, listOf(RuleFixtures.easyMi(6.0))),
                    RuleFixtures.workout(2, 3, listOf(RuleFixtures.easyMi(6.0))),
                    RuleFixtures.workout(3, 6, listOf(RuleFixtures.longMi(8.0))),
                ),
            )
        val card =
            RulesEngine
                .analyse(RuleFixtures.input(plan).copy(volumeCeiling = RuleFixtures.mi(16.0)))
                .single { it.ruleId == RuleIds.rule(1) }

        assertEquals("Week of 1 Mar: 20.0 mi scheduled, 16.0 mi allowed", title(card))
        assertEquals(listOf(1L, 2L, 3L), card.weekEdits.map { it.workoutId })
        assertEquals(card.weekEdits.size, card.planDiff.size)
        card.weekEdits.zip(card.planDiff).forEach { (edit, row) ->
            val volume = Units.MILES.distance(edit.volumeAfter)
            assertEquals("${formatShortDate(edit.date)} · ${edit.before.name}", row.label)
            assertTrue(checkNotNull(row.proposed).startsWith("$volume mi (−"), "$row")
            assertTrue(" ${formatDecimal(edit.volumeAfter / METERS_PER_MILE)}mi " in edit.after.text, edit.after.text)
        }
    }

    @Test
    fun `COORD-2 a cut run with strides is titled, explained and named by its easy running, the amount its text writes`() {
        val strides =
            RepeatBlock(
                6,
                listOf(
                    LeafStep(StepLabels.STRIDES, 20, null, null, null, StepIntensity.ACTIVE),
                    LeafStep(StepLabels.WALK_BACK, 60, null, null, null, StepIntensity.REST),
                ),
            )
        val plan =
            RuleFixtures.plan(
                listOf(
                    RuleFixtures.workout(1, 1, listOf(RuleFixtures.easyMi(6.0), strides)),
                    RuleFixtures.workout(2, 3, listOf(RuleFixtures.easyMi(6.0))),
                    RuleFixtures.workout(3, 6, listOf(RuleFixtures.longMi(8.0))),
                ),
            )
        // Rule 1's week card trims it with the week's other runs; a limited day trims it on its own.
        val week =
            RulesEngine
                .analyse(RuleFixtures.input(plan).copy(volumeCeiling = RuleFixtures.mi(16.0)))
                .weekEdits()
                .single { it.workoutId == 1L }
        val easyInWeek = checkNotNull(week.afterLeaves().first().distanceM) / METERS_PER_MILE
        val shownInWeek = Units.MILES.distance(easyInWeek * METERS_PER_MILE)
        assertEquals("Easy $shownInWeek mi + 6 Strides", week.after.name)
        assertTrue(" ${formatDecimal(easyInWeek)}mi " in week.after.text, week.after.text)

        val cut =
            RulesEngine
                .analyse(RuleFixtures.input(plan).copy(calendarSpans = listOf(RuleFixtures.limitedDays(1))))
                .single { it.ruleId == RuleIds.LIMITED && it.targetWorkoutId == 1L }
        val easy = checkNotNull(RuleFixtures.afterLeaves(cut).first().distanceM) / METERS_PER_MILE
        val shown = Units.MILES.distance(easy * METERS_PER_MILE)
        assertEquals("Shorten Tuesday's easy run to $shown mi", title(cut))
        assertTrue("Easy $shown mi + 6 Strides" == cut.after?.name, cut.after?.name)
        assertTrue(" ${formatDecimal(easy)}mi " in checkNotNull(cut.after).text, cut.after?.text)
    }

    @Test
    fun `AC 120 the category tag comes from the rule table and the card's meta line names the rule, the date and advisory cards`() {
        assertEquals(
            listOf("Layoff", "Volume", "Long run", "Quality", "Quality", "Volume", "Quality", "Injury", "Injury"),
            (0..8).map { categoryTag(suggestion().copy(ruleId = RuleIds.rule(it))) },
        )
        assertEquals("Injury", categoryTag(suggestion().copy(ruleId = RuleIds.INJURY_CONFIRM)))
        assertEquals("Threshold", categoryTag(suggestion().copy(ruleId = RuleIds.THRESHOLD)))

        val thursday = suggestion().copy(ruleId = RuleIds.rule(3), targetDate = LocalDate.of(2026, 12, 10).toKotlinLocalDate())
        assertEquals("§6 rule 3 · Thu 10 Dec", suggestionMeta(thursday, onCard = true))
        assertEquals("§6 rule 3 · Thu 10 Dec · advisory", suggestionMeta(thursday.copy(writable = false), onCard = true))
        assertEquals(
            "Threshold setting · advisory",
            suggestionMeta(suggestion().copy(ruleId = RuleIds.THRESHOLD, targetDate = null, writable = false), onCard = true),
        )
    }

    @Test
    fun `an advisory card's notice comes from its rule table entry`() {
        assertTrue("fitness anchor" in advisoryNotice(suggestion().copy(ruleId = RuleIds.THRESHOLD)))
        assertTrue("make it in intervals.icu" in advisoryNotice(suggestion().copy(ruleId = RuleIds.rule(1))))
    }
}
