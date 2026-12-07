package com.runningcoach.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.runningcoach.app.PendingPlanWrite
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.MethodId
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class WebPlanRecoveryPanelTest {
    @Test
    fun `another athlete's pending plan is identified and recovered for its owner`() =
        runComposeUiTest {
            val date = LocalDate(2026, 12, 8)
            val pending =
                PendingPlanWrite(
                    id = "other-pending",
                    athleteId = "other",
                    ownerId = "owner",
                    folderName = "Other plan",
                    folderStart = date,
                    startDate = date,
                    apply = false,
                    method = MethodId.DANIELS,
                    workouts = emptyList(),
                    record = PlanRecord(1, "owner", "other", "DANIELS"),
                )
            val checks = mutableListOf<Triple<String, String, Boolean>>()
            setContent {
                RunningCoachTheme(ThemeMode.DARK) {
                    WebPlanRecoveryPanel(
                        WebPlanRecoveryState(athleteId = "selected", pending = listOf(pending)),
                        "selected",
                        { if (it == "other") "Other athlete" else it },
                        { id, athlete, retry -> checks.add(Triple(id, athlete, retry)) },
                        { _, _ -> },
                    )
                }
            }
            onNodeWithText(
                "Unfinished plan for Other athlete: Other plan, folder week 2026-12-08, starting 2026-12-08. " +
                    "Check intervals.icu before continuing.",
            ).assertExists()
            onNodeWithText("Another athlete's unfinished plan may block creating a plan here.").assertExists()
            onNodeWithText("Check again").performClick()
            assertEquals(listOf(Triple("other-pending", "other", false)), checks)
        }

    @Test
    fun `retry and abandonment require confirmation and warn about late requests`() =
        runComposeUiTest {
            val date = LocalDate(2026, 12, 8)
            val pending =
                PendingPlanWrite(
                    id = "pending",
                    athleteId = "athlete",
                    ownerId = "owner",
                    folderName = "Plan",
                    folderStart = date,
                    startDate = date,
                    apply = false,
                    method = MethodId.DANIELS,
                    workouts = emptyList(),
                    record = PlanRecord(1, "owner", "athlete", "DANIELS"),
                )
            val checks = mutableListOf<Pair<String, Boolean>>()
            val abandons = mutableListOf<String>()
            setContent {
                RunningCoachTheme(ThemeMode.DARK) {
                    WebPlanRecoveryPanel(
                        WebPlanRecoveryState(athleteId = "athlete", pending = listOf(pending)),
                        "athlete",
                        { it },
                        { id, _, retry -> checks.add(id to retry) },
                        { id, _ -> abandons.add(id) },
                    )
                }
            }
            onNodeWithText("Check again").performClick()
            assertEquals(listOf("pending" to false), checks)
            onNodeWithText("Send again").performClick()
            onNodeWithText("The earlier request could still arrive. Sending again may create duplicates. Check intervals.icu first.")
                .assertExists()
            assertEquals(1, checks.size)
            onNodeWithText("I've checked — send again").performClick()
            assertEquals(listOf("pending" to false, "pending" to true), checks)
            onNodeWithText("Abandon").performClick()
            onNodeWithText("The earlier request could still arrive after abandoning. Check intervals.icu first; created items remain.")
                .assertExists()
            assertEquals(emptyList(), abandons)
            onNodeWithText("Cancel").performClick()
            onAllNodesWithText("I've checked — abandon").assertCountEquals(0)
            onNodeWithText("Abandon").performClick()
            onNodeWithText("I've checked — abandon").performClick()
            assertEquals(listOf("pending"), abandons)
        }
}
