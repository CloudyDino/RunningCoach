package com.runningcoach.ui

import com.runningcoach.domain.DAY_MONTH
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanDiffLine
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.RealignProposal
import com.runningcoach.domain.Rule
import com.runningcoach.domain.RuleFixtures.DANIELS
import com.runningcoach.domain.RuleFixtures.D_BANDS
import com.runningcoach.domain.RuleFixtures.FOLDER_ID
import com.runningcoach.domain.RuleFixtures.START
import com.runningcoach.domain.RuleFixtures.easyMi
import com.runningcoach.domain.RuleFixtures.input
import com.runningcoach.domain.RuleFixtures.longMi
import com.runningcoach.domain.RuleFixtures.mi
import com.runningcoach.domain.RuleFixtures.workout
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WORKOUT_ADVISORY_NOTICE
import com.runningcoach.domain.WeekEdit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.testing.syntheticSuggestion
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Suggestions triage list and the Dashboard's summary of it, as derived from the analysis, and the list's own state
 * ([TriageListState]): its filter, open rows and keys, never in a composable (DESIGN "Suggestions").
 */
class SuggestionTriageTest {
    // Thursday 10 Dec 2026 and the Monday of its week.
    private val thursday = LocalDate.of(2026, 12, 10)
    private val monday = LocalDate.of(2026, 12, 7)

    private fun suggestion(
        ruleId: String,
        fingerprint: String,
        writable: Boolean = true,
        action: SuggestionAction? = SuggestionAction.WorkoutEdit,
        date: LocalDate? = thursday,
        advisoryReason: String? = null,
    ) = syntheticSuggestion(
        ruleId,
        fingerprint,
        targetWorkoutId = 1,
        targetDate = date,
        writable = writable,
        action = action,
        advisoryReason = advisoryReason,
    )

    private val away =
        SuggestionAction.ReviseForAway(DateStretch(LocalDate.of(2026, 12, 12), LocalDate.of(2026, 12, 15)), emptyList(), null)

    /** An easy run on [date] trimmed from [fromMiles] to [toMiles], as rule 1's week card lists it. */
    private fun edit(
        date: LocalDate,
        fromMiles: Double,
        toMiles: Double,
    ): WeekEdit {
        val steps = listOf(LeafStep("easy", null, fromMiles * METERS_PER_MILE, DistanceUnit.MI, null, StepIntensity.ACTIVE))
        return WeekEdit(
            workoutId = date.dayOfYear.toLong(),
            date = date.toKotlinLocalDate(),
            kind = WorkoutKind.EASY,
            before = WorkoutSnapshot("Easy $fromMiles mi", steps, "- easy ${fromMiles}mi"),
            after = WorkoutSnapshot("Easy $toMiles mi", null, "- easy ${toMiles}mi"),
            cut = (fromMiles - toMiles) * METERS_PER_MILE,
            volumeAfter = toMiles * METERS_PER_MILE,
            volumeUnit = VolumeUnit.DISTANCE_M,
            writable = true,
        )
    }

    /** Rule 1's week card [fingerprint], bringing the week of its [edits] to its limit. */
    private fun week(
        fingerprint: String,
        vararg edits: WeekEdit,
    ): Suggestion =
        suggestion(RuleIds.rule(1), fingerprint, action = SuggestionAction.TrimWeek, date = null).copy(
            targetWorkoutId = null,
            title = "Week of ${mondayOnOrBefore(
                edits.first().date,
            ).toJavaLocalDate().format(DAY_MONTH)}: 20.0 mi scheduled, 18.0 mi allowed",
            weekEdits = edits.toList(),
        )

    /** Rule 1's week card [fingerprint] trimming one easy run on [date] from [fromMiles] to [toMiles]. */
    private fun trim(
        fingerprint: String,
        date: LocalDate,
        fromMiles: Double,
        toMiles: Double,
    ): Suggestion = week(fingerprint, edit(date, fromMiles, toMiles))

    @Test
    fun `the dashboard summary has a row per kind, the next away period, the trims' cut and the advisory ones last`() {
        val second = away.copy(stretch = DateStretch(LocalDate.of(2027, 1, 4), LocalDate.of(2027, 1, 8)))
        val suggestions =
            listOf(
                suggestion(RuleIds.AWAY, "a2", action = second),
                suggestion(RuleIds.AWAY, "a1", action = away),
                week("t1", edit(thursday, 4.0, 2.2), edit(thursday.plusDays(2), 4.0, 3.0)),
                trim("t2", thursday.plusWeeks(1), 5.0, 4.0),
                suggestion(RuleIds.rule(2), "l", writable = false),
            )

        val rows = suggestionSummary(suggestions, null, Units.MILES)

        assertEquals(
            listOf(
                SummaryRow("2 away periods", "12–15 Dec next"),
                SummaryRow("Trim 3 easy runs", "−3.8 mi over 2 weeks"),
                SummaryRow("For information", "1 suggestion RunningCoach won't write"),
            ),
            rows,
        )
        // The cut is summed as the cards' rows show each run's, not as cut exactly.
        val shownApart =
            suggestions.map { s ->
                if (s.fingerprint == "t2") s.copy(weekEdits = s.weekEdits.map { it.copy(shownCut = 0.9 * METERS_PER_MILE) }) else s
            }
        assertEquals(SummaryRow("Trim 3 easy runs", "−3.7 mi over 2 weeks"), suggestionSummary(shownApart, null, Units.MILES)[1])
        // One away period has no "next"; a kind's lone card is its own row; at most three rows.
        assertEquals(SummaryRow("1 away period", "12–15 Dec"), suggestionSummary(suggestions.drop(1).take(1), null, Units.MILES).single())
        val quality = suggestion(RuleIds.rule(3), "q")
        assertEquals(
            SummaryRow(rowTitle(quality, Units.MILES), suggestionMeta(quality)),
            suggestionSummary(listOf(quality), null, Units.MILES).single(),
        )
        assertEquals(1, suggestionSummary(suggestions, null, Units.MILES, limit = 1).size)
    }

    @Test
    fun `the actionable suggestions are grouped by kind, Away and Volume first, and only they are counted`() {
        val quality = suggestion(RuleIds.rule(3), "q")
        val trimmed = trim("t", thursday, 4.0, 3.0)
        val awayCard = suggestion(RuleIds.AWAY, "a", action = away)
        val advisory = suggestion(RuleIds.rule(2), "l", writable = false)

        val sorted = triage(listOf(quality, advisory, trimmed, awayCard))

        assertEquals(listOf(AWAY_KIND, VOLUME_KIND, "Quality"), sorted.groups.map { it.kind })
        // Realign leads; kinds outside the fixed order follow in the order they first appear.
        val realignCard = suggestion(RuleIds.REALIGN, "r", action = SuggestionAction.Realign(realignProposal))
        val long = suggestion(RuleIds.rule(2), "lr")
        assertEquals(
            listOf(REALIGN_KIND, AWAY_KIND, VOLUME_KIND, "Quality", kindOf(long)),
            triage(listOf(quality, long, trimmed, realignCard, awayCard, quality.copy(fingerprint = "q2"))).groups.map { it.kind },
        )
        assertEquals(listOf("Quality", kindOf(long)), triage(listOf(quality, long)).groups.map { it.kind })
        assertEquals(listOf(kindOf(long), "Quality"), triage(listOf(long, quality)).groups.map { it.kind })
        assertEquals("Away periods", sorted.groups.first().title)
        assertEquals(listOf(advisory), sorted.information)
        assertEquals(3, sorted.toReview)
        assertEquals(3, actionableCount(listOf(quality, advisory, trimmed, awayCard)))
        assertEquals(listOf(VOLUME_KIND), visibleGroups(sorted, TriageFilter.Kind(VOLUME_KIND)).map { it.kind })
        assertEquals(emptyList(), visibleGroups(sorted, TriageFilter.Information))
    }

    @Test
    fun `the For information group states its reason once, the external plan's, the one notice they share, or that they differ`() {
        val plain = suggestion(RuleIds.rule(2), "a", writable = false)
        val other =
            suggestion(RuleIds.AWAY, "b", writable = false, action = away, advisoryReason = "the plan was not built in RunningCoach")

        assertEquals(INFORMATION_EXTERNAL, informationReason(listOf(plain), fullyLabelled = false))
        val shared = informationReason(listOf(plain, plain.copy(fingerprint = "c")), fullyLabelled = true)
        assertEquals(WORKOUT_ADVISORY_NOTICE.removePrefix("Advisory only: ").removeSuffix("."), shared)
        // The group's line says it, so the card does not repeat it.
        assertEquals(false, cardSaysWhy(plain, shared))
        assertEquals(INFORMATION_MIXED, informationReason(listOf(plain, other), fullyLabelled = true))
        assertEquals(true, cardSaysWhy(other, INFORMATION_MIXED))
    }

    @Test
    fun `several week cards collapse into one row naming the runs, the weeks and the cut, and a single card does not`() {
        val group =
            SuggestionGroup(
                VOLUME_KIND,
                listOf(
                    week("a", edit(thursday, 4.0, 2.2), edit(thursday.plusDays(2), 4.0, 3.0)),
                    trim("c", thursday.plusWeeks(1), 5.0, 4.0),
                ),
            )

        val batch = trimBatch(group)!!

        assertEquals(3, batch.runs)
        assertEquals(2, batch.weeks)
        assertEquals("Easy 4.0 mi" to "Easy 2.2 mi", batch.first)
        assertEquals("Trim 3 easy runs across 2 weeks (−3.8 mi)", trimBatchTitle(batch, Units.MILES))
        val specificProblem = group.suggestions.map { it.copy(problem = "Weekly volume above the safe build rate") }
        assertEquals("Weekly volume above the safe build rate", trimBatchProblem(specificProblem))
        assertEquals(Rule.R1.violation, trimBatchProblem(group.suggestions))
        // Weeks over different limits name each limit once, not once per week.
        val mixedLimits =
            listOf(
                "Weekly volume above the safe build rate",
                "Weekly volume above the ceiling",
            ).zip(group.suggestions) { problem, s -> s.copy(problem = problem) }
        assertEquals("Weekly volume above the ceiling and the safe build rate", trimBatchProblem(mixedLimits))
        // One week card is its own row, however many runs it trims.
        assertNull(trimBatch(group.copy(suggestions = group.suggestions.take(1))))
        assertNull(trimBatch(group.copy(kind = "Quality")))
        // A volume card that is no week card stays a row of its own; a batch with a harder run counts "runs".
        val lone = suggestion(RuleIds.rule(1), "v")
        assertEquals(group.suggestions, trimBatch(group.copy(suggestions = group.suggestions + lone))?.suggestions)
        val harder =
            group.suggestions.mapIndexed { i, s ->
                if (i == 0) s.copy(weekEdits = s.weekEdits.mapIndexed { j, e -> if (j == 0) e.copy(kind = WorkoutKind.LONG) else e }) else s
            }
        assertEquals("Trim 3 runs across 2 weeks (−3.8 mi)", trimBatchTitle(trimBatch(group.copy(suggestions = harder))!!, Units.MILES))
        // Changes in different units have no one unit to add their cut up in.
        val mixed =
            group.suggestions.mapIndexed { i, s ->
                if (i == 0) s.copy(weekEdits = s.weekEdits.map { it.copy(volumeUnit = VolumeUnit.TIME_SEC) }) else s
            }
        assertEquals("Trim 3 easy runs across 2 weeks", trimBatchTitle(trimBatch(group.copy(suggestions = mixed))!!, Units.MILES))
    }

    @Test
    fun `a batch of trims to runs with a walk outside repeats is summed in the plan's measure, walks counted in an external plan`() {
        // Two weeks of two easy runs of 0.7 mi, a 0.25 mi walk and 2.9 mi, and a 3 mi long run within its share, over an
        // 8.6 mi ceiling: each week's card trims the easy runs. An external plan counts the walks in every figure (COR-1); a
        // plan generated since QA-24 none.
        val walk = LeafStep(StepLabels.WALK, null, mi(0.25), DistanceUnit.MI, D_BANDS.rest, StepIntensity.REST)
        val workouts =
            listOf(0, 1).flatMap { w ->
                listOf(
                    workout(10L * w + 1, 7 * w + 1, listOf(easyMi(0.7), walk, easyMi(2.9))),
                    workout(10L * w + 2, 7 * w + 3, listOf(easyMi(0.7), walk, easyMi(2.9))),
                    workout(10L * w + 3, 7 * w + 6, listOf(longMi(3.0))),
                )
            }
        for (external in listOf(true, false)) {
            val plan =
                WorkoutClassifier.classify(
                    FolderSnapshot(FOLDER_ID, "Spring", START),
                    workouts,
                    DANIELS,
                    null,
                    external = external,
                    walksCounted = external,
                )

            val trims = RulesEngine.analyse(input(plan).copy(volumeCeiling = mi(8.6))).filter { it.ruleId == RuleIds.rule(1) }

            assertEquals(listOf(listOf(1L, 2L), listOf(11L, 12L)), trims.map { t -> t.weekEdits.map { it.workoutId } })
            val batch = assertNotNull(trimBatch(triage(trims).groups.single { it.kind == VOLUME_KIND }))
            // Each trim's cut is its run before, as the rules measure it, less the figure its card names after.
            val edits = trims.flatMap { it.weekEdits }
            val cut = edits.sumOf { e -> plan.workouts.single { it.workout.id == e.workoutId }.volume - e.volumeAfter }
            assertEquals(cut, assertNotNull(batch.cut), 1e-6)
            assertTrue(
                trimBatchTitle(batch, Units.MILES).endsWith("(−${Units.MILES.volume(VolumeUnit.DISTANCE_M, cut)})"),
                trimBatchTitle(batch, Units.MILES),
            )
        }
    }

    @Test
    fun `an Away row says what it does to the plan and is tagged with its stretch`() {
        val card =
            suggestion(RuleIds.AWAY, "a", action = away, date = null).copy(
                planDiff =
                    listOf(
                        PlanDiffLine("Sat 12 Dec", "5 × 1000 m I", null),
                        PlanDiffLine("Sun 13 Dec", "Long run 10.5 mi", null),
                        PlanDiffLine("Wed 16 Dec", "2 × 15 min T", "Easy 8.0 mi"),
                    ),
            )

        assertEquals("Remove 2 workouts, ease the 1 after", rowTitle(card, Units.MILES))
        assertEquals("12–15 Dec", rowTag(card))
        assertEquals("Thu 10 Dec", rowTag(suggestion(RuleIds.rule(3), "q")))
        // Only easing, and a stretch across two months.
        val eased = card.copy(planDiff = card.planDiff.takeLast(1) + PlanDiffLine("Thu 17 Dec", "Long run 12 mi", "Long run 9 mi"))
        assertEquals("Ease 2 workouts", rowTitle(eased, Units.MILES))
        val newYear = card.copy(action = away.copy(stretch = DateStretch(LocalDate.of(2026, 12, 31), LocalDate.of(2027, 1, 4))))
        assertEquals("31 Dec – 4 Jan", rowTag(newYear))
    }

    private val realignProposal =
        RealignProposal(null, PlanIntent.NONE, emptyList(), emptyList(), emptyList(), null, null, emptyList(), null, null)

    // Two Away cards, a batch of three trims and a lone volume edit, and two advisory ones.
    private val awayA = suggestion(RuleIds.AWAY, "a1", action = away)
    private val awayB = suggestion(RuleIds.AWAY, "a2", action = away)
    private val trims = listOf(trim("t1", thursday, 4.0, 2.2), trim("t2", thursday.plusDays(2), 4.0, 3.0), trim("t3", thursday, 5.0, 4.0))
    private val lone = suggestion(RuleIds.rule(1), "v")
    private val advisory = listOf(suggestion(RuleIds.rule(2), "i1", writable = false), suggestion(RuleIds.rule(2), "i2", writable = false))
    private val sorted = triage(listOf(awayA, awayB) + trims + lone + advisory)

    @Test
    fun `J and K move through the rows in the order they show, an open batch's trims first and the advisory ones only when listed`() {
        val shown = sorted.groups
        assertEquals(listOf(awayA, awayB, lone), triageRowOrder(shown, emptySet(), advisory, informationShown = false))
        assertEquals(listOf(awayA, awayB) + trims + lone, triageRowOrder(shown, setOf(VOLUME_KIND), advisory, informationShown = false))
        assertEquals(advisory, triageRowOrder(emptyList(), emptySet(), advisory, informationShown = true))

        val list = TriageListState()
        val order = triageRowOrder(shown, emptySet(), advisory, informationShown = false)
        val reject = { _: Suggestion -> error("J and K never reject") }
        assertTrue(list.onKey(Shortcut.NextRow, order, reject))
        list.onKey(Shortcut.NextRow, order, reject)
        assertEquals("a2", list.focused)
        list.onKey(Shortcut.PreviousRow, order, reject)
        list.onKey(Shortcut.PreviousRow, order, reject)
        assertEquals("a1", list.focused, "held at the first row")
        assertFalse(list.onKey(Shortcut.Refresh, order, reject))
    }

    @Test
    fun `A only opens the focused row's card, never another row's and never a write, and R rejects it and moves on`() {
        val list = TriageListState()
        val order = triageRowOrder(sorted.groups, emptySet(), advisory, informationShown = false)
        val rejected = mutableListOf<Suggestion>()
        // A with no row focused opens nothing.
        list.onKey(Shortcut.ReviewRow, order) { rejected += it }
        assertEquals(emptySet(), list.opened)

        list.onKey(Shortcut.NextRow, order) { rejected += it }
        list.onKey(Shortcut.NextRow, order) { rejected += it }
        list.onKey(Shortcut.ReviewRow, order) { rejected += it }
        assertEquals(setOf("a2"), list.opened)
        assertEquals(emptyList(), rejected)

        list.onKey(Shortcut.RejectRow, order) { rejected += it }
        assertEquals(listOf(awayB), rejected)
        assertEquals("v", list.focused, "the row after the rejected one")
        list.toggle(lone)
        list.toggle(lone)
        assertEquals(setOf("a2"), list.opened)
    }

    @Test
    fun `a filter whose last card is gone goes back to To review with a note, and an Away card's Realign shows To review`() {
        val list = TriageListState()
        list.select(TriageFilter.Kind(AWAY_KIND))
        list.follow(setOf(TriageFilter.Kind(AWAY_KIND), TriageFilter.Kind(VOLUME_KIND)))
        assertEquals(TriageFilter.Kind(AWAY_KIND), list.filter)
        assertNull(list.note)

        // The last Away card is rejected.
        list.follow(setOf(TriageFilter.Kind(VOLUME_KIND)))
        assertEquals(TriageFilter.ToReview, list.filter)
        assertEquals("Nothing left under Away; showing everything to review.", list.note)
        list.select(TriageFilter.Kind(VOLUME_KIND))
        assertNull(list.note, "picking a filter clears the note")

        // The automatic Realign card is rejected under its own filter, then the advisory ones are all dismissed.
        list.select(TriageFilter.Kind(REALIGN_KIND))
        list.follow(emptySet())
        assertEquals("Nothing left under Realign; showing everything to review.", list.note)
        list.select(TriageFilter.Information)
        list.follow(emptySet())
        assertEquals(TriageFilter.ToReview, list.filter)
        assertEquals("Nothing left under For information; showing everything to review.", list.note)

        // An Away card opens the Realign card under To review, where it sits; under Realign it stays there.
        list.select(TriageFilter.Kind(AWAY_KIND))
        list.showRealign()
        assertEquals(TriageFilter.ToReview, list.filter)
        list.select(TriageFilter.Kind(REALIGN_KIND))
        list.showRealign()
        assertEquals(TriageFilter.Kind(REALIGN_KIND), list.filter)
    }
}
