package com.runningcoach.app

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.SecretStore
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.time.Clock

/**
 * Everything the app reaches outside itself. Only `Main.kt` builds the production instance, so tests supply a
 * `MockEngine` factory, an in-memory secret store, a temp-dir [prefs] and a fixed [clock]. Use one instance per app,
 * so [prefs] stays the single store whose updates are serialised; [planAnchors] holds each plan's anchor VDOT
 * (in memory unless given a file). Blocking secret-store, preferences and anchor I/O runs on [ioDispatcher], never on
 * the UI thread.
 */
class AppServices(
    val engineFactory: () -> HttpClientEngine,
    val secretStore: SecretStore,
    val prefs: PreferencesStore,
    val clock: Clock,
    val delayMillis: suspend (Long) -> Unit,
    val logger: (String) -> Unit,
    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    val planAnchors: PlanAnchorStore = PlanAnchorStore(),
) {
    /** A new intervals.icu client on a fresh engine; the caller owns and closes it. */
    fun clientFor(apiKey: String): IntervalsClient =
        IntervalsClient(engineFactory(), ApiCredentials(apiKey), IntervalsClient.BASE_URL, delayMillis, logger)
}
