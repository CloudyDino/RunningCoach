package com.runningcoach.ui

import com.runningcoach.app.CreateResult
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.WrittenObject
import com.runningcoach.domain.CheckResult
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.VerificationReport
import com.runningcoach.testing.PlanFixtures
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What a write's receipt says, and what the plan builder's review sheet shows before one (WriteResults.kt, ReplacePlanDialog.kt). */
class WriteResultsTest {
    private val thursday = LocalDate.of(2026, 12, 10)

    @Test
    fun `the receipt counts what was written and says from which day the old workouts went, never how many`() {
        val report = VerificationReport(listOf(CheckResult("Volume", CheckStatus.PASS, ""), CheckResult("Paces", CheckStatus.PASS, "")))
        val info = ReplaceInfo("Spring Half", 68, thursday.toKotlinLocalDate())
        val applied = CreateResult.Success(8, listOf(1L, 2L, 3L), applied = true, report = report, folderName = "Spring 10K")

        // The prompt counted 68, but the write may have skipped some (run or moved since), so the receipt gives no count.
        assertEquals("3 workouts written · Old workouts from Thu 10 Dec on removed · 2 of 2 checks pass", createdDetail(applied, info))
        assertEquals("3 workouts written · 2 of 2 checks pass", createdDetail(applied, null))
        assertEquals("3 workouts written · 2 of 2 checks pass", createdDetail(applied, info.copy(futureWorkoutEventCount = 0)))
        assertEquals("3 workouts written · 2 of 2 checks pass", createdDetail(applied.copy(deleteFailure = "1 of 68 left"), info))
        assertEquals("3 workouts written · 2 of 2 checks pass", createdDetail(applied, info.copy(deleteFrom = null)))
        assertEquals("3 workouts written · 2 of 2 checks pass", createdDetail(applied.copy(applied = false), info))
        val failing = VerificationReport(listOf(CheckResult("Volume", CheckStatus.FAIL, "over")))
        assertEquals(
            "1 workout written · calendar event updated",
            acceptedDetail(listOf(WrittenObject(WrittenObject.WORKOUT, "1"), WrittenObject(WrittenObject.EVENT, "9")), failing),
        )
        assertEquals("Applied to Alex Rivera's calendar.", appliedHeadline("Alex Rivera"))
    }

    @Test
    fun `an Accept's receipt says the calendar only when it wrote the workout's event, and the folder otherwise`() {
        val workout = WrittenObject(WrittenObject.WORKOUT, "1")

        assertEquals(
            "Applied to Alex Rivera's calendar.",
            acceptedHeadline(listOf(workout, WrittenObject(WrittenObject.EVENT, "9")), "Alex Rivera"),
        )
        assertEquals(FOLDER_ONLY_HEADLINE, acceptedHeadline(listOf(workout), "Alex Rivera"))
        assertEquals(
            "Written to Alex Rivera's intervals.icu settings.",
            acceptedHeadline(listOf(WrittenObject(WrittenObject.SPORT_SETTINGS, "7")), "Alex Rivera"),
        )
    }

    @Test
    fun `the plan builder's review sheet says what the new plan adds, from its first workout to its last`() {
        val plan = PlanFixtures.generate(PlanFixtures.request(DanielsMethod()))

        val review = newPlanReview(plan, "Alex Rivera")

        val dates = plan.workouts.map { it.date.toJavaLocalDate() }
        assertEquals(AddedWorkouts(plan.workouts.size, dates.min(), dates.max()), review.adds)
        assertEquals("Apply the new plan to Alex Rivera's calendar?", reviewTitle(review))
        assertEquals("Apply to Alex's calendar", applyLabel(review))
        assertEquals("Apply to the athlete's calendar", applyLabel(review.copy(athleteName = null)))
        assertEquals("New plan · review before applying", reviewCaption(review))
        assertEquals(
            "Adds 2 workouts from Thu 10 Dec to Thu 24 Dec.",
            addsText(AddedWorkouts(2, LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 24))),
        )
        assertNull(newPlanReview(null, null).adds)
    }
}
