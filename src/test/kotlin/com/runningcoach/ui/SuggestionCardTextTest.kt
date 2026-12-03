package com.runningcoach.ui

import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.GoalBeforeLayoff
import com.runningcoach.domain.GoalUpdate
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.ThresholdBasis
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
    private val basis = ThresholdBasis("Parkrun", day, 5000.0, 1200, 49.8, 589.0, 590.0, 562.0)
    private val write = SuggestionAction.WriteThreshold(7, 589.0, AnchorCandidate(AnchorSource.RACE, day, 5000.0, 1200.0, "r1"), 562.0)

    @Test
    fun `the card's button follows its action alone, Set goal and never Accept for a goal card with no goal (§0d AC 86)`() {
        val anchor = AnchorCandidate(AnchorSource.RACE, day, 5000.0, 1200.0, "r1")

        assertEquals(CardButton.SET_GOAL, cardButton(card(SuggestionAction.SetGoal)))
        assertEquals(CardButton.NONE, cardButton(card(null)))
        assertEquals(CardButton.ACCEPT, cardButton(card(SuggestionAction.WorkoutEdit)))
        assertEquals(CardButton.ACCEPT, cardButton(card(SuggestionAction.StoreGoal(GoalUpdate(3151, GoalBeforeLayoff(day, 3120))))))
        assertEquals(CardButton.ACCEPT, cardButton(card(SuggestionAction.WriteThreshold(7, 589.0, anchor, 562.0))))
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
}
