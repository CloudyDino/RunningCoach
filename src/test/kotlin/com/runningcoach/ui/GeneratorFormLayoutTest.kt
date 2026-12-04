package com.runningcoach.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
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
import kotlin.test.assertEquals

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
            for (label in SHOWN.values.flatten().toSet() + MAINTENANCE_HELP) {
                assertEquals(label in expected, label in shown, "$type: '$label'")
            }
            session.close()
        }

    @Test
    fun `AC 107 the ceiling help is the Maintenance plan's length for Maintenance, and the default's for the others`() {
        val volume = { metres: Double -> "${metres.toInt()} m" }

        assertEquals(
            "16 weeks in four 4-week blocks; rebuild it to extend",
            GeneratorState(planType = PlanType.MAINTENANCE).ceilingHelp(volume),
        )
        assertEquals(
            "Default 30000 m: builds from your current weekly volume at the books' safe rate",
            GeneratorState(planType = PlanType.BASE, defaultCeiling = 30_000.0).ceilingHelp(volume),
        )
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
                PlanType.MAINTENANCE to setOf("Plan name", "Start date", "Weekly ceiling", MAINTENANCE_HELP),
                PlanType.POST_RACE to setOf("Plan name", "Race run", "Race day", "Start date"),
            )
    }
}
