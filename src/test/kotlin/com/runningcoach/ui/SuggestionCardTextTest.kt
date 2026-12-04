package com.runningcoach.ui

import com.runningcoach.app.ReplaceInfo
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.GoalBeforeLayoff
import com.runningcoach.domain.GoalUpdate
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.Revisable
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.ThresholdBasis
import com.runningcoach.domain.WORKOUT_ADVISORY_NOTICE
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
    private val write = SuggestionAction.WriteThreshold(7, 589.0, AnchorCandidate(AnchorSource.RACE, day, 5000.0, 1200.0, "r1"), 562.0)

    @Test
    fun `the card's button follows its action alone`() {
        val anchor = AnchorCandidate(AnchorSource.RACE, day, 5000.0, 1200.0, "r1")

        assertEquals(CardButton.NONE, cardButton(card(null)))
        assertEquals(CardButton.ACCEPT, cardButton(card(SuggestionAction.WorkoutEdit)))
        assertEquals(CardButton.ACCEPT, cardButton(card(SuggestionAction.StoreGoal(GoalUpdate(3151, GoalBeforeLayoff(day, 3120))))))
        assertEquals(CardButton.ACCEPT, cardButton(card(SuggestionAction.WriteThreshold(7, 589.0, anchor, 562.0))))
        assertEquals(CardButton.ACCEPT, cardButton(card(revise)))
    }

    @Test
    fun `an Away card that can be accepted and the revised plan's replace prompt say the old plan's workouts stay (Manual check M2)`() {
        val away = card(revise).copy(notes = listOf("Goal 50:00 → 51:00"))

        assertEquals(listOf("Goal 50:00 → 51:00"), awayCardNotes(away), "an advisory card writes nothing, so it says nothing of it")
        val notes = awayCardNotes(away.copy(writable = true))
        assertEquals("Goal 50:00 → 51:00", notes.first())
        assertEquals(
            "Accepting writes a revised copy of this plan from tomorrow and applies it in place of the current one. " +
                "The current plan's workouts from tomorrow on stay in intervals.icu; clear them there, as RunningCoach never " +
                "deletes anything.",
            notes.last(),
        )
        assertEquals(
            "\"Spring 10K\" is applied, with 12 of its workouts on the calendar from today. The revised plan is applied in its " +
                "place from tomorrow. The current plan's workouts from tomorrow on stay in intervals.icu; clear them there, as " +
                "RunningCoach never deletes anything.",
            replacePlanText(ReplaceInfo(7, "Spring 10K", 12), REVISION_REPLACES),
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
