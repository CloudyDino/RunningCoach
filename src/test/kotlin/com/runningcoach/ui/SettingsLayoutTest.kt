package com.runningcoach.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.runningcoach.app.AppServices
import com.runningcoach.data.API_KEY_ACCOUNT
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.OAUTH_TOKEN_ACCOUNT
import com.runningcoach.data.PreferencesStore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.TEST_API_KEY
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ThemeMode
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Settings rendered offscreen, with no image written, so its layout is checked on every test run. */
class SettingsLayoutTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `settings exposes the local form display choice and saves the selection`() =
        runBlocking {
            val prefs = PreferencesStore(dir.resolve("preferences.json")).apply { save(AppPreferences(ownerAthleteId = OWNER)) }
            val secrets = InMemorySecretStore().apply { entries[API_KEY_ACCOUNT] = TEST_API_KEY }
            val server = FakeIntervalsServer()
            val main = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
            val holders = CoroutineScope(coroutineContext + SupervisorJob())
            val services = AppServices({ server.engine }, secrets, prefs, Clock.systemUTC(), {}, {}, main)
            val connect = ConnectHolder(services, holders).also { it.restore().join() }
            val display = DisplayHolder(PreferencesDisplayStore(services), holders)
            val scene =
                ImageComposeScene(1440, 960, Density(1f), coroutineContext) {
                    RunningCoachTheme(ThemeMode.DARK) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            SettingsPage(connect, connect.state.value.session!!, display, DesktopChrome, LockState(emptyList()))
                        }
                    }
                }
            try {
                settle(scene)
                scene.bounds("Form shown as")
                scene.bounds("Follow intervals.icu")
                scene.click(scene.bounds("Percent of fitness").center)
                settle(scene)

                assertEquals(FormDisplay.PERCENT_OF_FITNESS, display.state.value.formDisplay)
                assertTrue(display.state.value.formAsPercent)
                assertEquals("PERCENT_OF_FITNESS", prefs.load().display.formDisplay)
            } finally {
                scene.close()
                connect.state.value.session
                    ?.close()
                holders.cancel()
            }
        }

    /** The log-out confirmation opens below the account row, left-aligned in its column, not in the row (SPEC AC 122). */
    @Test
    fun `AC 122 the log-out confirmation opens below the account row, not in its trailing slot`() =
        runBlocking {
            val prefs = PreferencesStore(dir.resolve("preferences.json")).apply { save(AppPreferences(ownerAthleteId = OWNER)) }
            val secrets = InMemorySecretStore().apply { entries[API_KEY_ACCOUNT] = TEST_API_KEY }
            val server = FakeIntervalsServer()
            // Holders, preference I/O and rendering share this one thread, as they share the UI thread in the app.
            val main = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
            val holders = CoroutineScope(coroutineContext + SupervisorJob())
            val services = AppServices({ server.engine }, secrets, prefs, Clock.systemUTC(), {}, {}, main)
            val connect = ConnectHolder(services, holders).also { it.restore().join() }
            val display = DisplayHolder(PreferencesDisplayStore(services), holders)
            val scene =
                ImageComposeScene(1440, 960, Density(1f), coroutineContext) {
                    RunningCoachTheme(ThemeMode.DARK) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            SettingsPage(connect, connect.state.value.session!!, display, DesktopChrome, LockState(emptyList()))
                        }
                    }
                }
            try {
                settle(scene)
                scene.click(scene.bounds("Log out").center)
                settle(scene)

                val panel = scene.bounds("Log out of intervals.icu?")
                assertTrue(panel.top > scene.bounds("Replace key").bottom, "$panel")
                // In the row's trailing slot it would start right of the owner's id line.
                assertTrue(panel.left < scene.bounds("$OWNER · key in memory").left, "$panel")
            } finally {
                scene.close()
                connect.state.value.session
                    ?.close()
                holders.cancel()
            }
        }

    @Test
    fun `OAuth account shows disconnect instead of replace key`() =
        runBlocking {
            val prefs =
                PreferencesStore(
                    dir.resolve("preferences.json"),
                ).apply { save(AppPreferences(ownerAthleteId = OWNER, oauthSignIn = true)) }
            val secrets = InMemorySecretStore().apply { entries[OAUTH_TOKEN_ACCOUNT] = "synthetic-token" }
            val server = FakeIntervalsServer()
            val main = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
            val holders = CoroutineScope(coroutineContext + SupervisorJob())
            val services = AppServices({ server.engine }, secrets, prefs, Clock.systemUTC(), {}, {}, main)
            val connect = ConnectHolder(services, holders).also { it.restore().join() }
            val display = DisplayHolder(PreferencesDisplayStore(services), holders)
            val scene =
                ImageComposeScene(1440, 960, Density(1f), coroutineContext) {
                    RunningCoachTheme(ThemeMode.DARK) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            SettingsPage(connect, connect.state.value.session!!, display, DesktopChrome, LockState(emptyList()))
                        }
                    }
                }
            try {
                settle(scene)
                scene.bounds("$OWNER · OAuth token in memory")
                assertFalse(scene.nodes().any { "Replace key" in it.labels() })
                scene.click(scene.bounds("Disconnect").center)
                settle(scene)
                scene.bounds("Disconnect intervals.icu?")
                assertTrue(scene.nodes().any { "Disconnect" in it.labels() })
            } finally {
                scene.close()
                connect.state.value.session
                    ?.close()
                holders.cancel()
            }
        }

    @Test
    fun `typing a found athlete's id does not add them until Add athlete is pressed`() =
        runBlocking {
            val prefs = PreferencesStore(dir.resolve("preferences.json")).apply { save(AppPreferences(ownerAthleteId = OWNER)) }
            val secrets = InMemorySecretStore().apply { entries[API_KEY_ACCOUNT] = TEST_API_KEY }
            val server = FakeIntervalsServer()
            repeat(5) { server.onJson(HttpMethod.Get, "/athlete/$COACHED", body = """{"id":"$COACHED","name":"Coached Runner"}""") }
            val main = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
            val holders = CoroutineScope(coroutineContext + SupervisorJob())
            val services = AppServices({ server.engine }, secrets, prefs, Clock.systemUTC(), {}, {}, main)
            val connect = ConnectHolder(services, holders).also { it.restore().join() }
            val display = DisplayHolder(PreferencesDisplayStore(services), holders)
            val scene =
                ImageComposeScene(1440, 960, Density(1f), coroutineContext) {
                    RunningCoachTheme(ThemeMode.DARK) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            SettingsPage(connect, connect.state.value.session!!, display, DesktopChrome, LockState(emptyList()))
                        }
                    }
                }
            try {
                settle(scene)
                connect.onAddAthleteInput(COACHED).join()
                // The lookup has answered: recomposing with it found must not add the athlete on its own.
                repeat(MAX_FRAMES.toInt()) { if (server.requests.none { it.path == "/athlete/$COACHED" }) settle(scene) }
                repeat(5) { settle(scene) }
                assertFalse(COACHED in prefs.load().coachedAthleteIds)
                assertFalse(
                    COACHED in
                        connect.state.value.session!!
                            .athleteIds,
                )
            } finally {
                scene.close()
                connect.state.value.session
                    ?.close()
                holders.cancel()
            }
        }

    private suspend fun settle(scene: ImageComposeScene) {
        var frame = 0L
        do {
            delay(FRAME_MS)
            scene.render(++frame * FRAME_MS * 1_000_000)
        } while (scene.hasInvalidations() && frame < MAX_FRAMES)
    }

    private fun ImageComposeScene.click(point: Offset) {
        sendPointerEvent(PointerEventType.Press, point)
        sendPointerEvent(PointerEventType.Release, point)
    }

    private fun ImageComposeScene.nodes(): List<SemanticsNode> = semanticsOwners.flatMap { descendants(it.unmergedRootSemanticsNode) }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    private fun SemanticsNode.labels(): List<String> = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    /** The bounds of the first node labelled [label]. */
    private fun ImageComposeScene.bounds(label: String): Rect = nodes().first { label in it.labels() }.boundsInRoot

    private companion object {
        const val OWNER = "i900001"
        const val COACHED = "i900002"
        const val FRAME_MS = 16L
        const val MAX_FRAMES = 120L
    }
}
