package com.runningcoach.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import com.runningcoach.app.AppServices

/** Desktop bootstrap: connection, platform services and the shared app root. */
@Composable
fun App(
    services: AppServices,
    initialTab: AppTab = AppTab.DASHBOARD,
    shortcuts: ShortcutRouter? = null,
) {
    val scope = rememberCoroutineScope()
    val connect = remember { ConnectHolder(services, scope).also { it.restore() } }
    val platform = remember { desktopPlatform(services) }
    RunningCoachApp(platform, connect, initialTab, shortcuts)
}
