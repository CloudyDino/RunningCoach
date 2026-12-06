package com.runningcoach.ui

import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanValidation
import com.runningcoach.testing.PlanFixtures
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The empty preview's checklist and the line saying why Create is disabled (DESIGN "Plan builder"). */
class PreviewChecklistTest {
    private val anchor = AnchorCandidate(AnchorSource.RACE, LocalDate.of(2026, 10, 18).toKotlinLocalDate(), HALF_MARATHON_M, 5900.0, "r1")
    private val form =
        GeneratorState(
            raceDistanceM = HALF_MARATHON_M,
            startDate = LocalDate.of(2026, 12, 14),
            selectedAnchor = anchor,
            computedCurrentVolume = 40000.0,
        )
    private val names: (Double) -> String = { RACE_DISTANCE_LABELS.getValue(it) }

    private fun lines(state: GeneratorState) =
        previewChecklist(state, names).map { if (it.done) "✓ ${it.label}: ${it.value}" else "· ${it.label}" }

    @Test
    fun `a race plan lists what it has and the race date it still needs, and Create says to add it`() {
        assertEquals(
            listOf(
                "✓ Method: Daniels",
                "✓ Race distance: half marathon",
                "· Race date",
                "✓ Start: Mon 14 Dec 2026",
                "✓ Fitness anchor: Half marathon 1:38:20, 18 Oct",
            ),
            lines(form),
        )
        assertEquals("Add a race date to create the plan.", createBlockedReason(form, previewChecklist(form, names)))
    }

    @Test
    fun `without an anchor or a current volume both are still needed, and a post-race plan needs its race day`() {
        val bare = form.copy(selectedAnchor = null, computedCurrentVolume = null, raceDate = LocalDate.of(2027, 3, 21))
        assertEquals(listOf("· Fitness anchor", "· Current weekly volume"), lines(bare).filter { it.startsWith("·") })
        assertEquals(
            "Add a race result or a hard effort to create the plan.",
            createBlockedReason(bare, previewChecklist(bare, names)),
        )
        val postRace = form.copy(planType = PlanType.POST_RACE)
        assertEquals(listOf("· Race day"), lines(postRace).filter { it.startsWith("·") })
    }

    @Test
    fun `while loading the reason says so, while writing there is none, and with nothing missing the preview is building`() {
        assertEquals("Reading the athlete's runs from intervals.icu…", createBlockedReason(form.copy(loading = true), emptyList()))
        assertNull(createBlockedReason(form.copy(writing = true), emptyList()))
        assertEquals(
            "The preview is building.",
            createBlockedReason(form.copy(raceDate = LocalDate.of(2027, 3, 21)), previewChecklist(form, names).filter { it.done }),
        )
    }

    @Test
    fun `with every item done the reason is the first field error but the name's, else why the plan is blocked`() {
        val complete = form.copy(raceDate = LocalDate.of(2027, 3, 21))
        val done = previewChecklist(complete, names)
        val errors =
            linkedMapOf(GeneratorHolder.FIELD_NAME to "Enter a plan name.", PlanRequestValidator.FIELD_RUNS_PER_WEEK to "Too many runs.")
        assertEquals("Too many runs.", createBlockedReason(complete.copy(fieldErrors = errors), done))
        val weeks =
            linkedMapOf(
                GeneratorHolder.FIELD_NAME to "Enter a plan name.",
                PlanRequestValidator.FIELD_WEEKS to "Plans run 4 to 30 weeks.",
            )
        assertEquals("Plans run 4 to 30 weeks.", createBlockedReason(complete.copy(fieldErrors = weeks), done))
        // The name alone never stands for the reason before a preview: the preview builds without one.
        assertEquals(
            "The preview is building.",
            createBlockedReason(complete.copy(fieldErrors = errors.filterKeys { it == GeneratorHolder.FIELD_NAME }), done),
        )
        assertEquals("Race too close.", createBlockedReason(complete.copy(validation = PlanValidation.Blocked("Race too close.")), done))
    }

    @Test
    fun `with a preview the only reason left is a missing plan name`() {
        val preview = PlanFixtures.generate(PlanFixtures.request(DanielsMethod()))
        val built = form.copy(raceDate = LocalDate.of(2027, 3, 21), preview = preview)
        assertEquals("Add a plan name to create the plan.", createBlockedReason(built.copy(name = " "), emptyList()))
        assertNull(createBlockedReason(built.copy(name = "Spring Half"), emptyList()))
    }

    @Test
    fun `a Base plan's weeks are done at the default or as typed, and still needed while their field has an error`() {
        val base = form.copy(planType = PlanType.BASE)
        assertEquals("✓ Weeks: ${PlanRequestValidator.DEFAULT_BASE_WEEKS} full weeks", lines(base)[1])
        assertEquals("✓ Weeks: 10 full weeks", lines(base.copy(baseWeeks = "10"))[1])
        val invalid = base.copy(baseWeeks = "abc", fieldErrors = mapOf(PlanRequestValidator.FIELD_WEEKS to "Enter whole weeks."))
        assertEquals("· Weeks", lines(invalid)[1])
        assertEquals("Add the plan's weeks to create the plan.", createBlockedReason(invalid, previewChecklist(invalid, names)))
    }
}
