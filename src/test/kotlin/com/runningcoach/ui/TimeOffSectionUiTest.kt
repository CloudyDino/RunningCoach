package com.runningcoach.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.AvailabilityService
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.PreferencesStore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Settings → Time off and injuries in Compose (availability SPEC AC 61–64, SPEC-3, TEST-5, COR-7), on a synthetic
 * intervals.icu calendar, today Tue 8 Dec 2026: an event with sport limits offers Delete but no Edit, with its reason, and
 * a row's confirmation opens under that row.
 */
@OptIn(ExperimentalTestApi::class)
class TimeOffSectionUiTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()

    // The owner's events: a holiday with sport limits set in intervals.icu, then an older sick span.
    private val events =
        mutableListOf(
            """{"id":21,"category":"HOLIDAY","start_date_local":"2026-12-20T00:00:00","end_date_local":"2026-12-23T00:00:00",""" +
                """"name":"Holiday","training_availability":"LIMITED","can_train_sports":["Ride"]}""",
            """{"id":22,"category":"SICK","start_date_local":"2026-12-01T00:00:00","end_date_local":"2026-12-03T00:00:00",""" +
                """"name":"Flu","training_availability":"UNAVAILABLE"}""",
        )

    init {
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"timezone":"UTC"}""")
        server.on(HttpMethod.Get, "/athlete/$OWNER/events") { respondJson(events.joinToString(",", "[", "]")) }
        server.on(HttpMethod.Delete, "/athlete/$OWNER/events/\\d+") { request ->
            events.removeIf { "\"id\":${request.url.encodedPath.substringAfterLast('/')}," in it }
            respondJson("{}")
        }
    }

    /** Runs [test] on the section, once its rows are listed. */
    private fun onSection(test: ComposeUiTest.(TimeOffHolder) -> Unit) {
        val listed = events.size
        val store = PreferencesStore(dir.resolve("preferences.json")).also { it.save(AppPreferences()) }
        val clock = Clock.fixed(Instant.parse("2026-12-08T08:00:00Z"), ZoneOffset.UTC)
        val services = AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {})
        val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val holder = testTimeOffHolder(session, scope)
            runComposeUiTest {
                setContent { RunningCoachTheme(ThemeMode.DARK) { Column { TimeOffSection(holder) } } }
                runBlocking {
                    withTimeout(TIMEOUT_MS) { holder.state.first { it.events.size == listed || it.eventsError != null } }
                }
                assertEquals(listed, holder.state.value.events.size, holder.state.value.eventsError)
                waitForIdle()
                test(holder)
            }
        } finally {
            scope.cancel()
            session.close()
        }
    }

    private fun ComposeUiTest.top(text: String): Float = onNodeWithText(text, substring = true).fetchSemanticsNode().boundsInRoot.top

    /** The [label] button of the row whose text starts with [type], the nearest below that text. */
    private fun ComposeUiTest.button(
        label: String,
        type: String,
    ) = onAllNodesWithText(label).fetchSemanticsNodes().minBy { kotlin.math.abs(it.boundsInRoot.top - top(type)) }

    @Test
    fun `TEST-5 SPEC-3 an event with sport limits shows why it can't be edited here and can still be deleted, under its own row`() =
        onSection { holder ->
            onNodeWithText(AvailabilityService.SPORT_LIMITS).assertExists()
            assertEquals(1, onAllNodesWithText(AvailabilityService.SPORT_LIMITS).fetchSemanticsNodes().size)
            onAllNodesWithText("Edit")[0].assertIsNotEnabled()
            onAllNodesWithText("Edit")[1].assertIsEnabled()
            assertTrue(button("Edit", "Holiday ·").boundsInRoot.top < top("Sick ·"))

            onAllNodesWithText("Delete")[0].assertIsEnabled().performClick()
            waitForIdle()

            // The confirmation opens under the holiday's row, above the next row (COR-7).
            val question = "Delete Holiday"
            assertTrue(top(question) > top("Holiday ·") && top(question) < top("Sick ·"), "${top(question)}")
            onNodeWithText("This can't be undone.", substring = true).assertExists()
            holder.spans.confirmRemoval()!!.let { runBlocking { it.join() } }
            runBlocking { withTimeout(TIMEOUT_MS) { holder.state.first { it.events.size == 1 } } }

            assertEquals(listOf("DELETE /athlete/$OWNER/events/21"), server.writes().map { "${it.method} ${it.path}" })
        }

    @Test
    fun `entries that ended more than 90 days ago are behind a Show older button that expands them in place`() {
        events +=
            """{"id":23,"category":"INJURED","start_date_local":"2026-06-01T00:00:00","end_date_local":"2026-06-04T00:00:00",""" +
            """"name":"Calf","training_availability":"UNAVAILABLE"}"""
        onSection { holder ->
            onNodeWithText(TimeOffHolder.CURRENT_HEADING, ignoreCase = true).assertExists()
            onNodeWithText(TimeOffHolder.RECENT_HEADING, ignoreCase = true).assertExists()
            onNodeWithText("Injured ·", substring = true).assertDoesNotExist()
            assertTrue(top(TimeOffHolder.CURRENT_HEADING.uppercase()) < top("Holiday ·"))
            assertTrue(top("Holiday ·") < top(TimeOffHolder.RECENT_HEADING.uppercase()))
            assertTrue(top(TimeOffHolder.RECENT_HEADING.uppercase()) < top("Sick ·"))

            // A real button, reached and pressed from the keyboard.
            val toggle = onNodeWithText("Show older (1)").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            toggle.requestFocus().assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            waitForIdle()

            onNodeWithText("Hide older (1)").assertExists()
            assertTrue(top("Hide older (1)") < top("Injured ·"))
            assertTrue(top("Sick ·") < top("Hide older (1)"))
            button("Delete", "Injured ·").let { assertTrue(it.config.contains(SemanticsActions.OnClick)) }
            onAllNodesWithText("Edit")[2].assertIsEnabled().performClick()
            waitForIdle()
            assertEquals(
                23L,
                holder.spans.state.value.editor
                    ?.shown
                    ?.eventId,
            )

            onNodeWithText("Hide older (1)").performClick()
            waitForIdle()
            onNodeWithText("Injured ·", substring = true).assertDoesNotExist()
            onNodeWithText("Show older (1)").assertExists()
        }
    }

    @Test
    fun `deleting an older entry counts it out of the toggle, and deleting the last one removes the toggle`() {
        events +=
            listOf(
                """{"id":23,"category":"INJURED","start_date_local":"2026-06-01T00:00:00","end_date_local":"2026-06-04T00:00:00",""" +
                    """"name":"Calf","training_availability":"UNAVAILABLE"}""",
                """{"id":24,"category":"INJURED","start_date_local":"2026-03-10T00:00:00","end_date_local":"2026-03-11T00:00:00",""" +
                    """"name":"Ankle","training_availability":"UNAVAILABLE"}""",
            )
        onSection { holder ->
            onNodeWithText("Show older (2)").performClick()
            waitForIdle()

            for ((left, label) in listOf(1 to "Hide older (1)", 0 to null)) {
                // The older rows follow the Holiday's and the Sick's, so the first older one's Delete is the third.
                onAllNodesWithText("Delete")[2].performClick()
                waitForIdle()
                holder.spans.confirmRemoval()!!.let { runBlocking { it.join() } }
                runBlocking { withTimeout(TIMEOUT_MS) { holder.state.first { it.events.size == 2 + left } } }
                waitForIdle()

                assertEquals(left, onAllNodesWithText("Injured ·", substring = true).fetchSemanticsNodes().size)
                if (label != null) onNodeWithText(label).assertExists()
            }
            assertEquals(0, onAllNodesWithText("older (", substring = true).fetchSemanticsNodes().size)
            assertEquals(
                listOf("DELETE /athlete/$OWNER/events/23", "DELETE /athlete/$OWNER/events/24"),
                server.writes().map { "${it.method} ${it.path}" },
            )
        }
    }

    private companion object {
        const val OWNER = "i900001"
        const val TIMEOUT_MS = 30_000L
    }
}
