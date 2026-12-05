package com.runningcoach.ui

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
import com.runningcoach.domain.PlanType
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Path
import java.time.LocalDate
import kotlin.test.assertEquals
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
        holder: GeneratorHolder,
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

    @ParameterizedTest(name = "{0}")
    @EnumSource(PlanType::class)
    fun `the form shows no help line under its fields, prefilled or not, but a Race plan's start date counts the weeks`(type: PlanType) =
        runTest {
            val (session, holder) = GeneratorTestbed(dir).holder(this)
            val start = LocalDate.of(2027, 3, 8)
            val state =
                GeneratorState(
                    planType = type,
                    startDate = start,
                    raceDate = start.plusWeeks(12),
                    defaultCeiling = 30_000.0,
                    computedCurrentVolume = 20_000.0,
                    prefilled = Prefill.entries.toSet(),
                )

            val shown = texts(state, holder)

            val hints =
                listOf("From your", "edit if you like", "Blank for", "safe rate", "Optional", "full weeks", "rebuild it", "Predicted")
            assertEquals(emptyList(), shown.filter { text -> hints.any { it in text } })
            assertEquals(type == PlanType.RACE, assertNotNull(state.weeksHelp()) in shown)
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
