package com.runningcoach

import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import com.runningcoach.app.AppServices
import com.runningcoach.app.PlanAnchorStore
import com.runningcoach.data.AppInfo
import com.runningcoach.data.KeyringSecretStore
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.defaultAppDataDir
import com.runningcoach.ui.App
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.delay
import java.time.Clock

/** Launches the RunningCoach desktop window; the only place the production HTTP engine and services are built. */
fun main() {
    val services =
        AppServices(
            { CIO.create() },
            KeyringSecretStore(AppInfo.NAME),
            PreferencesStore(defaultAppDataDir().resolve("preferences.json")),
            Clock.systemDefaultZone(),
            { delay(it) },
            { System.err.println(it) },
            planAnchors = PlanAnchorStore(defaultAppDataDir().resolve("plan-anchors.json")),
        )
    application {
        Window(onCloseRequest = ::exitApplication, title = AppInfo.NAME) {
            App(services)
        }
    }
}
