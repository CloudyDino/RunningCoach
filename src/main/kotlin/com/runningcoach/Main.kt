package com.runningcoach

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.runningcoach.app.AppServices
import com.runningcoach.data.AppInfo
import com.runningcoach.data.KeyringSecretStore
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.SecretStore
import com.runningcoach.data.defaultAppDataDir
import com.runningcoach.resources.Res
import com.runningcoach.resources.app_icon
import com.runningcoach.ui.App
import com.runningcoach.ui.ShortcutRouter
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.painterResource
import java.awt.Dimension
import java.awt.Taskbar
import java.io.ByteArrayInputStream
import java.time.Clock
import javax.imageio.ImageIO

/** Smallest window the layout supports: half of a small laptop screen. */
private const val MIN_WIDTH = 640
private const val MIN_HEIGHT = 600

/**
 * The desktop's services on [secretStore] and [prefs]: the production HTTP engine, the system clock, and calendar
 * workout edits on, as the desktop can recover an interrupted one (DOMAIN "Moving and deleting calendar workouts").
 */
internal fun desktopServices(
    secretStore: SecretStore,
    prefs: PreferencesStore,
): AppServices =
    AppServices(
        { CIO.create() },
        secretStore,
        prefs,
        Clock.systemDefaultZone(),
        { delay(it) },
        { System.err.println(it) },
        calendarWorkoutEdits = true,
    )

/** Launches the RunningCoach desktop window; the only place the production HTTP engine and services are built. */
fun main() {
    val services = desktopServices(KeyringSecretStore(AppInfo.NAME), PreferencesStore(defaultAppDataDir().resolve("preferences.json")))
    setDockIcon()
    val shortcuts = ShortcutRouter()
    application {
        Window(
            onCloseRequest = ::exitApplication,
            onPreviewKeyEvent = shortcuts::onKeyEvent,
            title = AppInfo.NAME,
            icon = painterResource(Res.drawable.app_icon),
            state = rememberWindowState(size = DpSize(1280.dp, 860.dp)),
        ) {
            LaunchedEffect(Unit) { window.minimumSize = Dimension(MIN_WIDTH, MIN_HEIGHT) }
            App(services, shortcuts = shortcuts)
        }
    }
}

/**
 * Sets the macOS dock and taskbar icon at runtime; `Window(icon = …)` only covers the window itself, and an unpackaged
 * `./gradlew run` has no bundle icon, so the JVM's default would show.
 */
private fun setDockIcon() {
    runCatching {
        if (!Taskbar.isTaskbarSupported() || !Taskbar.getTaskbar().isSupported(Taskbar.Feature.ICON_IMAGE)) return
        ImageIO.read(ByteArrayInputStream(runBlocking { Res.readBytes("files/app_icon.png") }))?.let { Taskbar.getTaskbar().iconImage = it }
    }.onFailure { System.err.println("Could not set the dock icon: ${it.message}") }
}
