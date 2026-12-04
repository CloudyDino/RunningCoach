package com.runningcoach.app

import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.testing.syntheticSuggestion
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SuggestionTextTest {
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
