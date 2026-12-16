package com.runningcoach.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Path
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The plan form's fields per plan type, rendered offscreen with no image written (SPEC AC 105–108). */
class GeneratorFormLayoutTest {
    @TempDir
    lateinit var dir: Path

    /** Every text the form shows for [state]. */
    private fun texts(
        state: GeneratorState,
        holder: SharedGeneratorHolder,
    ): Set<String> {
        val scene =
            ImageComposeScene(FORM_WIDTH, FORM_HEIGHT, Density(1f)) {
                RunningCoachTheme(ThemeMode.DARK) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { FormCard(state, holder) }
                }
            }
        try {
            scene.render()
            return scene.semanticsOwners
                .flatMap { descendants(it.unmergedRootSemanticsNode) }
                .flatMap { node ->
                    node.config
                        .getOrNull(SemanticsProperties.Text)
                        .orEmpty()
                        .map { it.text }
                }.toSet()
        } finally {
            scene.close()
        }
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    /** The texts [PlanNoticeRows] shows for [state]. */
    private fun noticeTexts(
        state: GeneratorState,
        holder: SharedGeneratorHolder,
    ): List<String> {
        val scene =
            ImageComposeScene(FORM_WIDTH, FORM_HEIGHT, Density(1f)) {
                RunningCoachTheme(ThemeMode.DARK) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        Column { PlanNoticeRows(state, holder) }
                    }
                }
            }
        try {
            scene.render()
            return scene.semanticsOwners
                .flatMap { descendants(it.unmergedRootSemanticsNode) }
                .flatMap { node ->
                    node.config
                        .getOrNull(SemanticsProperties.Text)
                        .orEmpty()
                        .map { it.text }
                }
        } finally {
            scene.close()
        }
    }

    /** A 12-week Daniels 10K for a 6 mi a week runner on 3 runs whose longest recent run is [longestMiles]. */
    private fun sixMilePlan(longestMiles: Double): GeneratedPlan {
        val request =
            PlanFixtures.request(
                DanielsMethod(),
                runsPerWeek = 3,
                ceiling = null,
                currentVolume = 6.0 * METERS_PER_MILE,
                recentLongestRun = longestMiles * METERS_PER_MILE,
            )
        return PlanFixtures.generate(request.copy(volumeCeiling = PlanRequestValidator.defaultCeiling(request)))
    }

    @Test
    fun `TEST-1 the form shows QA-27's long-run note when week 1's long run starts below the recent longest, else none`() =
        runTest {
            val bed = GeneratorTestbed(dir)
            bed.athlete(GeneratorTestbed.OWNER)
            val (session, holder) = bed.holder(this)
            val below = sixMilePlan(3.0)
            val week1 = below.weeks.first { it.fullWeek == 1 }.index
            val held = sixMilePlan(below.workouts.filter { it.weekIndex == week1 }.maxOf { it.volume } / METERS_PER_MILE)

            assertTrue("Long runs start below your recent 3.0 mi and build up." in noticeTexts(GeneratorState(preview = below), holder))
            assertTrue(noticeTexts(GeneratorState(preview = held), holder).none { it.startsWith("Long runs start below") })
            session.close()
        }

    @ParameterizedTest(name = "{0}")
    @EnumSource(PlanType::class)
    fun `AC 105 to 108 each plan type shows its own fields and none of the others'`(type: PlanType) =
        runTest {
            val (session, holder) = GeneratorTestbed(dir).holder(this)

            val shown = texts(GeneratorState(planType = type), holder)

            val expected = SHOWN.getValue(type)
            for (label in SHOWN.values.flatten().toSet()) {
                assertEquals(label in expected, label in shown, "$type: '$label'")
            }
            session.close()
        }

    @Test
    fun `computed starting values and projected-history notice are not form inputs or notices`() =
        runTest {
            val (session, holder) = GeneratorTestbed(dir).holder(this)
            try {
                val state =
                    GeneratorState(
                        planType = PlanType.MAINTENANCE,
                        today = LocalDate.of(2026, 12, 12).toKotlinLocalDate(),
                        projectedFigures =
                            ProjectedStartingFigures(
                                qualityWeeks = 0,
                                usesProjection = false,
                                basis = ProgressionBasis(recentLongestRun = 4.5 * METERS_PER_MILE),
                                pattern = null,
                                readiness = null,
                                projectedAnchor = null,
                            ),
                    )

                val shown = texts(state, holder)

                listOf("Starting fitness", "Fitness (CTL)", "Fatigue (ATL)", "Longest recent run").forEach {
                    assertFalse(it in shown, "'$it' should not be shown")
                }
                assertTrue("Starting weekly volume" in shown)
                assertTrue("Fitness anchor" in shown)
                assertFalse(shown.any { it.contains("No remaining planned runs") })
                assertFalse(shown.any { it.contains("Projected longest recent run") })
            } finally {
                session.close()
            }
        }

    @ParameterizedTest(name = "{0}")
    @EnumSource(PlanType::class)
    fun `the form shows no help line under its fields, prefilled or not, but a Race plan's start date counts the weeks`(type: PlanType) =
        runTest {
            val (session, holder) = GeneratorTestbed(dir).holder(this)
            val start = LocalDate.of(2027, 3, 8)
            val state =
                GeneratorState(
                    planType = type,
                    startDate = start.toKotlinLocalDate(),
                    raceDate = start.plusWeeks(12).toKotlinLocalDate(),
                    defaultCeiling = 30_000.0,
                    computedCurrentVolume = 20_000.0,
                    prefilled = Prefill.entries.toSet(),
                )

            val shown = texts(state, holder)

            assertEquals(emptyList(), shown.filter { text -> OLD_HINTS.any { it in text } })
            assertEquals(type == PlanType.RACE, assertNotNull(state.weeksHelp()) in shown)
            session.close()
        }

    @Test
    fun `TEST-4 a passed race's Post-race offer, and the Race form a load prefilled, render with no help line`() =
        runTest {
            val bed = GeneratorTestbed(dir)
            val raceDate = bed.today.minusDays(PASSED_DAYS)
            val record =
                PlanRecord(
                    APPLIED_ID,
                    GeneratorTestbed.OWNER,
                    GeneratorTestbed.OWNER,
                    MethodId.DANIELS.name,
                    raceDate = "$raceDate",
                    raceDistanceMeters = TEN_K_M,
                    requestedStartDate = "${raceDate.minusWeeks(RACE_WEEKS)}",
                    planType = PlanType.RACE.name,
                )
            bed.store.save(AppPreferences(plans = mapOf("$APPLIED_ID" to record)))
            // An availability, a calendar race to name the plan after it, and the anchor that predicts the goal.
            bed.athlete(
                GeneratorTestbed.OWNER,
                appliedPlanId = APPLIED_ID,
                profile =
                    """{"id":"${GeneratorTestbed.OWNER}",""" +
                        """"training_availability":[{"day_of_week":4,"training_availability":"LIMITED"}]}""",
            )
            val (session, holder) = bed.holder(this)
            holder.load().join()
            val offered = holder.state.value
            assertEquals(PlanType.POST_RACE, offered.planType, "the passed race's offer, which had its own help line")
            assertTrue(Prefill.PLAN_TYPE in offered.prefilled)

            assertEquals(emptyList(), texts(offered, holder).filter { text -> OLD_HINTS.any { it in text } })

            holder.setPlanType(PlanType.RACE)
            waitForPreview()
            val race = holder.state.value
            assertTrue(race.prefilled.isNotEmpty(), "${race.prefilled}")
            assertEquals(emptyList(), texts(race, holder).filter { text -> OLD_HINTS.any { it in text } })
            session.close()
        }

    @Test
    fun `a press on Create and apply while a field has an error shows every error and writes nothing (DESIGN Forms)`() =
        runTest {
            val bed = GeneratorTestbed(dir)
            bed.athlete(GeneratorTestbed.OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            waitForPreview()
            val fresh = holder.state.value
            assertTrue(fresh.fieldErrors.isNotEmpty())
            assertEquals(emptyMap(), fresh.shownErrors)
            val scene =
                ImageComposeScene(FORM_WIDTH, FORM_HEIGHT, Density(1f)) {
                    RunningCoachTheme(ThemeMode.DARK) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            PreviewCard(fresh, holder, "Alex Rivera")
                        }
                    }
                }
            try {
                scene.render()
                val button =
                    scene.semanticsOwners
                        .flatMap { descendants(it.unmergedRootSemanticsNode) }
                        .first { node ->
                            node.config
                                .getOrNull(SemanticsProperties.Text)
                                .orEmpty()
                                .any { it.text == "Create and apply" }
                        }
                val at = button.boundsInRoot.center
                scene.sendPointerEvent(PointerEventType.Press, at)
                scene.sendPointerEvent(PointerEventType.Release, at)
            } finally {
                scene.close()
            }
            testScheduler.runCurrent()

            val pressed = holder.state.value
            assertEquals(pressed.fieldErrors, pressed.shownErrors)
            assertNull(pressed.replacePrompt)
            assertTrue(bed.server.writes().isEmpty())
            session.close()
        }

    private companion object {
        const val FORM_WIDTH = 1200
        const val FORM_HEIGHT = 2400
        const val APPLIED_ID = 31L
        const val PASSED_DAYS = 6L
        const val RACE_WEEKS = 12L

        /**
         * A piece of every help line the builder dropped (U2): where a prefilled value came from (the race, the start,
         * recent runs, availability, the calendar, the passed race, the goal's prediction), the current-volume and ceiling
         * lines, the Base weeks range, the goal's "Optional" and the Maintenance help.
         */
        val OLD_HINTS =
            listOf(
                "From your",
                "edit if you like",
                "Blank for",
                "safe rate",
                "Optional",
                "full weeks",
                "rebuild it",
                "Predicted",
                "has passed",
                "Fills in from",
            )

        /** The labels each plan type's form shows, out of every type-specific label (SPEC AC 105–108). */
        val SHOWN =
            mapOf(
                PlanType.RACE to
                    setOf(
                        "Plan name",
                        "Race distance",
                        "Start date",
                        "Race date",
                        "Goal time",
                        "Down weeks",
                        "Weekly ceiling",
                    ),
                PlanType.BASE to setOf("Plan name", "Weeks", "Start date", "Down weeks", "Target weekly volume"),
                PlanType.MAINTENANCE to setOf("Plan name", "Start date", "Weekly ceiling"),
                PlanType.POST_RACE to setOf("Plan name", "Race run", "Race day", "Start date"),
            )
    }
}
