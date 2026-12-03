package com.runningcoach.app

import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.WorkoutSnapshot
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SuggestionTextTest {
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
