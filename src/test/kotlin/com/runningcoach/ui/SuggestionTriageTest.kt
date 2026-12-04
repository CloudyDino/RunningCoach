package com.runningcoach.ui

import com.runningcoach.app.CreateResult
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.WrittenObject
import com.runningcoach.domain.CheckResult
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanDiffLine
import com.runningcoach.domain.PlanPhaseName
import com.runningcoach.domain.ProposedChange
import com.runningcoach.domain.Rule
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WORKOUT_ADVISORY_NOTICE
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.domain.Zone
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The Suggestions triage list, the Realign card's chart and verdict, the review sheet and the receipt, as derived from
 * the analysis, the proposal and the write results, never in a composable (DESIGN "Suggestions").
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
    ) = Suggestion(
        ruleId = ruleId,
        reason = "Synthetic reason. More.",
        citation = "Synthetic citation",
        targetWorkoutId = 1,
        targetDate = date,
        groupId = null,
        writable = writable,
        before = null,
        after = null,
        currentValue = null,
        proposedValue = null,
        fingerprint = fingerprint,
        action = action,
        advisoryReason = advisoryReason,
    )

    private val away =
        SuggestionAction.ReviseForAway(DateStretch(LocalDate.of(2026, 12, 12), LocalDate.of(2026, 12, 15)), emptyList(), null)

    /** An easy run on [date] trimmed from [fromMiles] to [toMiles]. */
    private fun trim(
        fingerprint: String,
        date: LocalDate,
        fromMiles: Double,
        toMiles: Double,
    ): Suggestion {
        val steps = listOf(LeafStep("easy", null, fromMiles * METERS_PER_MILE, DistanceUnit.MI, null, StepIntensity.ACTIVE))
        return suggestion(RuleIds.rule(1), fingerprint, date = date).copy(
            before = WorkoutSnapshot("Easy $fromMiles mi", steps, "- easy ${fromMiles}mi"),
            after = WorkoutSnapshot("Easy $toMiles mi", null, "- easy ${toMiles}mi"),
            afterVolume = toMiles * METERS_PER_MILE,
            volumeUnit = VolumeUnit.DISTANCE_M,
            change = ProposedChange.TRIM,
            targetKind = WorkoutKind.EASY,
        )
    }

    @Test
    fun `the dashboard summary has a row per kind, the next away period, the trims' cut and the advisory ones last`() {
        val second = away.copy(stretch = DateStretch(LocalDate.of(2027, 1, 4), LocalDate.of(2027, 1, 8)))
        val suggestions =
            listOf(
                suggestion(RuleIds.AWAY, "a2", action = second),
                suggestion(RuleIds.AWAY, "a1", action = away),
                trim("t1", thursday, 4.0, 2.2),
                trim("t2", thursday.plusWeeks(1), 5.0, 4.0),
                suggestion(RuleIds.rule(2), "l", writable = false),
            )

        val rows = suggestionSummary(suggestions, null, Units.MILES)

        assertEquals(
            listOf(
                SummaryRow("2 away periods", "12–15 Dec next"),
                SummaryRow("Trim 2 easy runs", "−2.8 mi over 2 weeks"),
                SummaryRow("For information", "1 suggestion RunningCoach won't write"),
            ),
            rows,
        )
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
    fun `several trims collapse into one row naming the runs, the weeks and the cut, and a single trim does not`() {
        val group =
            SuggestionGroup(
                VOLUME_KIND,
                listOf(
                    trim("a", thursday, 4.0, 2.2),
                    trim("b", thursday.plusDays(2), 4.0, 3.0),
                    trim("c", thursday.plusWeeks(1), 5.0, 4.0),
                ),
            )

        val batch = trimBatch(group)!!

        assertEquals(3, batch.runs)
        assertEquals(2, batch.weeks)
        assertEquals("Trim 3 easy runs across 2 weeks (−3.8 mi)", trimBatchTitle(batch, Units.MILES))
        assertEquals(Rule.R1.checkName, TRIM_BATCH_RULE)
        assertNull(trimBatch(group.copy(suggestions = group.suggestions.take(1))))
        assertNull(trimBatch(group.copy(kind = "Quality")))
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
    }

    private fun workout(
        date: LocalDate,
        title: String,
        miles: Double,
        zone: Zone = Zone.E,
    ) = DatedWorkout(date, ChipWorkout(title, zone), miles * METERS_PER_MILE)

    // Three weeks now: 10, 20 and 30 mi; realigned: 8 mi, nothing while away, then 30 mi with a different session.
    private val current =
        listOf(
            workout(thursday, "Easy 10 mi", 10.0),
            workout(monday.plusWeeks(1).plusDays(2), "2 × 15 min T", 20.0, Zone.T),
            workout(monday.plusWeeks(2).plusDays(3), "5 × 1000 m I", 30.0, Zone.I),
        )
    private val proposed =
        listOf(
            workout(thursday, "Easy 8 mi", 8.0),
            workout(monday.plusWeeks(2).plusDays(3), "4 × 1000 m T", 30.0, Zone.T),
        )

    private fun weeks() =
        realignWeeks(
            current,
            proposed,
            thursday,
            { if (it == monday.plusWeeks(2)) PlanPhaseName.PEAK else null },
            listOf(DateStretch(monday.plusWeeks(1).plusDays(1), monday.plusWeeks(1).plusDays(2))),
        )

    @Test
    fun `the chart's weeks run from the first day's Monday, each in its phase, away when the stretch empties it`() {
        val weeks = weeks()

        assertEquals(listOf(monday, monday.plusWeeks(1), monday.plusWeeks(2)), weeks.map { it.monday })
        assertEquals(listOf(PlanPhaseName.BASE, PlanPhaseName.BASE, PlanPhaseName.PEAK), weeks.map { it.phase })
        // Two days away mark a week only when the realigned week is empty.
        assertEquals(listOf(false, true, false), weeks.map { it.away })
        assertEquals(listOf(10.0, 20.0, 30.0), weeks.map { it.nowVolume / METERS_PER_MILE })
        assertEquals(listOf(8.0, 0.0, 30.0), weeks.map { it.proposedVolume / METERS_PER_MILE })
        val fourDays = realignWeeks(current, proposed, thursday, awayStretches = listOf(DateStretch(monday, monday.plusDays(3))))
        assertEquals(true, fourDays.first().away)
    }

    @Test
    fun `the biggest changes are the weeks moving most, in date order, with the workouts they drop and add`() {
        val changes = biggestChanges(weeks(), count = 2)

        assertEquals(listOf(monday, monday.plusWeeks(1)), changes.map { it.week.monday })
        assertEquals(listOf("Easy 10 mi") to listOf("Easy 8 mi"), changes[0].removed.map { it.title } to changes[0].added.map { it.title })
        assertEquals(
            listOf("2 × 15 min T") to emptyList<String>(),
            changes[1].removed.map { it.title } to changes[1].added.map { it.title },
        )
        // A week whose volume holds is no change, whatever its workouts.
        assertEquals(2, biggestChanges(weeks()).size)
        assertEquals(
            listOf(ChipWorkout("b")) to listOf(ChipWorkout("c")),
            chipChanges(listOf(ChipWorkout("a"), ChipWorkout("b")), listOf(ChipWorkout("a"), ChipWorkout("c"))),
        )
    }

    @Test
    fun `the review lists each replaced day and what the realigned plan adds`() {
        val days = replacedDays(weeks())

        assertEquals(listOf("Thu 10 Dec", "Wed 16 Dec", "Thu 24 Dec"), days.map { it.label })
        assertEquals(emptyList(), days[1].proposed)
        assertEquals(AddedWorkouts(2, thursday, monday.plusWeeks(2).plusDays(3)), addedWorkouts(weeks()))
        assertNull(addedWorkouts(emptyList()))
    }

    @Test
    fun `the verdict names the peak, the race kept or moved and the goal`() {
        val chart =
            RealignChart(
                title = "Realign Spring Half from tomorrow",
                weeks = weeks(),
                unit = VolumeUnit.DISTANCE_M,
                ceiling = null,
                firstDay = thursday,
                raceDate = LocalDate.of(2027, 3, 21),
                raceBefore = LocalDate.of(2027, 3, 21),
                goalBefore = 6300,
                goalAfter = 6363,
            )

        assertEquals(
            listOf("Peak" to "30.0 → 30.0 mi", "Race" to "Sun 21 Mar, unchanged", "Goal" to "1:45:00 → 1:46:03"),
            realignVerdict(chart, Units.MILES),
        )
        assertEquals(
            "Race" to "Sun 28 Mar, moved from Sun 21 Mar",
            realignVerdict(chart.copy(raceDate = LocalDate.of(2027, 3, 28)), Units.MILES)[1],
        )
        val review = realignReview(chart, "Alex Rivera")
        assertEquals("Apply the realigned plan to Alex Rivera's calendar?", reviewTitle(review))
        assertEquals("Realign · review before applying", reviewCaption(review))
        assertEquals("Apply to Alex's calendar", applyLabel(review))
        assertEquals(6300 to 6363, review.goal)
        assertEquals("Apply to the athlete's calendar", applyLabel(review.copy(athleteName = null)))
        assertEquals("Adds 2 workouts from Thu 10 Dec to Thu 24 Dec.", addsText(review.adds!!))
    }

    @Test
    fun `the receipt counts what was written, and removed only once applied with none left behind`() {
        val report = VerificationReport(listOf(CheckResult("Volume", CheckStatus.PASS, ""), CheckResult("Paces", CheckStatus.PASS, "")))
        val info = ReplaceInfo(7, "Spring Half", 68, thursday)
        val applied = CreateResult.Success(8, listOf(1L, 2L, 3L), applied = true, report = report)

        assertEquals("3 workouts written · 68 old workouts removed · 2 of 2 checks pass", createdDetail(applied, info))
        assertEquals("3 workouts written · 2 of 2 checks pass", createdDetail(applied.copy(deleteFailure = "1 of 68 left"), info))
        assertEquals("3 workouts written · 2 of 2 checks pass", createdDetail(applied, info.copy(deleteFrom = null)))
        assertEquals("3 workouts written · 2 of 2 checks pass", createdDetail(applied.copy(applied = false), info))
        val failing = VerificationReport(listOf(CheckResult("Volume", CheckStatus.FAIL, "over")))
        assertEquals(
            "1 workout written · plan applied again",
            acceptedDetail(listOf(WrittenObject(WrittenObject.WORKOUT, "1"), WrittenObject(WrittenObject.TRAINING_PLAN, "i1")), failing),
        )
        assertEquals("Applied to Alex Rivera's calendar.", appliedHeadline("Alex Rivera"))
    }
}
