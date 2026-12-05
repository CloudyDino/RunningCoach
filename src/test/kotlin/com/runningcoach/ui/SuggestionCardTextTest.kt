package com.runningcoach.ui

import com.runningcoach.app.ReplaceInfo
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.CheckNames
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.GoalBeforeLayoff
import com.runningcoach.domain.GoalUpdate
import com.runningcoach.domain.LaterRaceNote
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.RealignOption
import com.runningcoach.domain.RealignProposal
import com.runningcoach.domain.RealignedPlan
import com.runningcoach.domain.Realigner
import com.runningcoach.domain.Revisable
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.ThresholdBasis
import com.runningcoach.domain.WORKOUT_ADVISORY_NOTICE
import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SuggestionCardTextTest {
    private val day = LocalDate.of(2027, 3, 4)

    private fun card(
        action: SuggestionAction?,
        threshold: ThresholdBasis? = null,
    ) = Suggestion(
        ruleId = "§6 rule 0",
        reason = "Synthetic reason.",
        citation = "Synthetic citation",
        targetWorkoutId = null,
        targetDate = null,
        groupId = null,
        writable = false,
        before = null,
        after = null,
        currentValue = "9:22/mi",
        proposedValue = "9:49/mi",
        fingerprint = "fp",
        action = action,
        threshold = threshold,
    )

    // A setting of 9:22/mi against a T pace of 9:49/mi (589 s/mi), in km 5:49 and 6:06.
    private val basis = ThresholdBasis("Parkrun", day, 5000.0, 1200, 49.8, 589.0, PaceBand(585.0, 595.0), 562.0)
    private val revise =
        SuggestionAction.ReviseForAway(
            DateStretch(LocalDate.of(2027, 3, 10), LocalDate.of(2027, 3, 16)),
            emptyList(),
            null,
        )
    private val realign: RealignProposal by lazy {
        val plan = PlanFixtures.generate(PlanFixtures.athleteRequest(DanielsMethod()))
        RealignProposal(
            realigned = RealignedPlan.Rebuilt(plan),
            intent = plan.intent,
            diff = emptyList(),
            failingChecks = emptyList(),
            options = emptyList(),
            option = null,
            raceDate = plan.spec.raceDate,
            notes = listOf("Goal 50:00 → 50:30"),
            goal = null,
            layoff = null,
        )
    }
    private val write = SuggestionAction.WriteThreshold(7, 589.0, AnchorCandidate(AnchorSource.RACE, day, 5000.0, 1200.0, "r1"), 562.0)

    @Test
    fun `the card's button follows its action alone`() {
        val anchor = AnchorCandidate(AnchorSource.RACE, day, 5000.0, 1200.0, "r1")

        assertEquals(CardButton.NONE, cardButton(card(null)))
        assertEquals(CardButton.ACCEPT, cardButton(card(SuggestionAction.WorkoutEdit)))
        assertEquals(CardButton.ACCEPT, cardButton(card(SuggestionAction.StoreGoal(GoalUpdate(3151, GoalBeforeLayoff(day, 3120))))))
        assertEquals(CardButton.ACCEPT, cardButton(card(SuggestionAction.WriteThreshold(7, 589.0, anchor, 562.0))))
        assertEquals(CardButton.ACCEPT, cardButton(card(revise)))
        assertEquals(CardButton.ACCEPT, cardButton(card(SuggestionAction.Realign(realign))))
    }

    @Test
    fun `an Away card running into the taper says so with its earliest race date (SPEC AC 77)`() {
        val note = LaterRaceNote(LocalDate.of(2027, 6, 5))

        assertEquals(
            listOf("Your return from time away runs into the peak and taper; consider a later race, on or after Sat 5 Jun 2027."),
            awayCardNotes(card(revise.copy(laterRace = note, realignOffered = true))),
        )
    }

    @Test
    fun `a Realign card says what Accept writes and leaves, else the checks it fails by name, and its replace prompt (SPEC AC 145, 146)`() {
        assertEquals(
            listOf(
                "Goal 50:00 → 50:30",
                "Accepting writes the realigned plan from today on and applies it in place of the current one. The current " +
                    "plan's planned workouts from today on are deleted from intervals.icu. If you've already run today, " +
                    "today's workout stays and the change starts tomorrow.",
            ),
            realignCardNotes(realign),
        )
        val failing = realign.copy(failingChecks = listOf(CheckNames.LONG_RUN, "Long run within its share of each week"))
        assertEquals(
            listOf("Goal 50:00 → 50:30", "Accept is disabled: the realigned plan fails long-run; Long run within its share of each week."),
            realignCardNotes(failing),
        )
        assertEquals(listOf(Realigner.TOO_CLOSE), realignCardNotes(realign.copy(realigned = null, notes = listOf(Realigner.TOO_CLOSE))))
        assertEquals(
            "\"Spring 10K\" is applied. The realigned plan is applied in its place. 12 planned workouts from " +
                "Thu 11 Mar on will be deleted from intervals.icu.",
            replacePlanText(ReplaceInfo("Spring 10K", 12, LocalDate.of(2027, 3, 11)), REALIGN_REPLACES),
        )
        assertEquals(listOf("Shift later", "Rebuild from this week"), RealignOption.entries.map(::realignOptionLabel))
    }

    @Test
    fun `an Away card that can be accepted and the revised plan's replace prompt say the old plan's future workouts are deleted`() {
        val away = card(revise).copy(notes = listOf("Goal 50:00 → 51:00"))

        assertEquals(listOf("Goal 50:00 → 51:00"), awayCardNotes(away), "an advisory card writes nothing, so it says nothing of it")
        val notes = awayCardNotes(away.copy(writable = true))
        assertEquals("Goal 50:00 → 51:00", notes.first())
        assertEquals(
            "Accepting writes a revised copy of this plan from today on and applies it in place of the current one. " +
                "The current plan's planned workouts from today on are deleted from intervals.icu. If you've already run " +
                "today, today's workout stays and the change starts tomorrow.",
            notes.last(),
        )
        assertEquals(
            "\"Spring 10K\" is applied. The revised plan is applied in its place. 1 planned workout from " +
                "Thu 11 Mar on will be deleted from intervals.icu.",
            replacePlanText(ReplaceInfo("Spring 10K", 1, LocalDate.of(2027, 3, 11)), REVISION_REPLACES),
        )
        assertEquals(
            "\"Spring 10K\" is applied. Applying the new plan replaces it. 0 planned workouts from Thu 11 Mar on will be " +
                "deleted from intervals.icu.",
            replacePlanText(ReplaceInfo("Spring 10K", 0, LocalDate.of(2027, 3, 11)), NEW_PLAN_REPLACES),
        )
        // SEC-1: without the athlete's time zone nothing is counted, so the prompt says the old workouts stay.
        assertEquals(
            "\"Spring 10K\" is applied. Applying the new plan replaces it. Old workouts won't be deleted because the " +
                "athlete's time zone is unknown; remove them in intervals.icu.",
            replacePlanText(ReplaceInfo("Spring 10K", 0, null), NEW_PLAN_REPLACES),
        )
    }

    @Test
    fun `an advisory Away card's notice says why it cannot be accepted, else the rule's notice (SPEC AC 61, 75)`() {
        val away = card(revise).copy(ruleId = RuleIds.AWAY)

        assertEquals(WORKOUT_ADVISORY_NOTICE, advisoryNotice(away))
        assertEquals(
            "Advisory only: this plan is not the athlete's applied plan, so RunningCoach does not revise it; analyse the applied plan.",
            advisoryNotice(away.copy(advisoryReason = Revisable.NOT_APPLIED.reason)),
        )
    }

    @Test
    fun `an Away card is titled by its stretch's first and last days (SPEC AC 62)`() {
        assertEquals("Away 10 Mar – 16 Mar", cardTitle(card(revise), Units.MILES))
    }

    @Test
    fun `a preview row's line is the reason's first sentence and whether the card can be accepted (SPEC AC 107)`() {
        val advisory = card(null).copy(reason = "Quality volume 22% over plan. Shorten the reps.")

        assertEquals("Quality volume 22% over plan · advisory", suggestionMeta(advisory))
        assertEquals("Synthetic reason · actionable", suggestionMeta(card(SuggestionAction.WorkoutEdit).copy(writable = true)))
    }

    @Test
    fun `the threshold confirmation names the change and says workouts keep their paces and past zone colouring changes (§0d AC 88)`() {
        val text = thresholdConfirmText(write, Units.MILES)

        assertTrue("changes from 9:22 /mi to 9:49 /mi." in text, text)
        assertTrue("Workouts carry explicit pace ranges and will not change." in text, text)
        assertTrue("Zone colouring of past runs will change." in text, text)
        assertTrue("from not set to" in thresholdConfirmText(write.copy(settingSecPerMi = null), Units.MILES))
    }

    @Test
    fun `a threshold card and its confirmation use only the display unit`() {
        val title = cardTitle(card(null, basis), Units.KILOMETRES)
        val confirm = thresholdConfirmText(write, Units.KILOMETRES)

        assertEquals("Run threshold pace 5:49 /km → 6:06 /km", title)
        for (text in listOf(title, confirm)) assertFalse("/mi" in text, text)
        // Without a basis the card is titled as any other.
        assertEquals("9:22/mi → 9:49/mi", cardTitle(card(null), Units.KILOMETRES))
    }

    @Test
    fun `a threshold card's basis shows the anchor distance in the display unit and the plan's T band only when there is one`() {
        // An off-standard effort of 11,366.52 m: 7.06 mi, 11.37 km.
        val effort = basis.copy(anchorName = "Tempo effort", distanceM = 11366.52, timeSec = 4132, vdot = 32.2)

        assertEquals(
            listOf("Anchor: Tempo effort, 4 Mar 2027, 7.1 mi in 1:08:52 (VDOT 32.2)", "Plan's T pace 9:45–9:55 /mi"),
            thresholdBasisLines(effort, Units.MILES),
        )
        val km = thresholdBasisLines(effort, Units.KILOMETRES)
        assertTrue(km.first().contains(", 11.4 km in "), "$km")
        assertTrue(km.none { "/mi" in it }, "$km")
        assertEquals(
            listOf("Anchor: Tempo effort, 4 Mar 2027, 7.1 mi in 1:08:52 (VDOT 32.2)"),
            thresholdBasisLines(effort.copy(planTPace = null), Units.MILES),
        )
        assertTrue(thresholdBasisLines(basis, Units.KILOMETRES).first().contains(", 5K in "))
    }
}
