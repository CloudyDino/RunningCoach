package com.runningcoach.web

import com.runningcoach.app.BrowserWriteGuard
import com.runningcoach.app.BrowserWriteResources
import com.runningcoach.app.ConnectedSession
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserCredentialStore
import com.runningcoach.data.CredentialChoice
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.OAUTH_CLIENT_ID
import com.runningcoach.data.SecretStore
import com.runningcoach.data.WebStorage
import com.runningcoach.ui.ConnectPlatform
import com.runningcoach.ui.SignInHolder
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlin.js.Promise

/** Opens the app's session on a signed-in client: (client, owner id, athlete ids, athlete name) to session. */
typealias SessionOpener<S> = (IntervalsClient, String, List<String>, (String) -> String) -> S

/**
 * The browser's sign-in: credentials and account ids in the tab's `sessionStorage` (and `localStorage` only when the
 * user opts to be remembered), OAuth through a full-page redirect back to this page, and the API with Basic or Bearer
 * auth on the browser engine [engineFactory] makes. Returns the holder, already started: a returning OAuth callback is
 * removed from the address and finished, otherwise the saved connection, if any, is restored.
 */
fun <S : ConnectedSession> startBrowserSignIn(
    engineFactory: () -> HttpClientEngine,
    scope: CoroutineScope,
    logger: (String) -> Unit,
    openSession: SessionOpener<S>,
): SignInHolder<S> {
    val credentials = BrowserCredentialStore(WebStorage("sessionStorage"), WebStorage("localStorage"))
    val redirect = BrowserOAuthRedirect(WebStorage("sessionStorage"), WindowLocation)
    return browserSignInHolder(BrowserConnectPlatform(engineFactory, credentials, logger, openSession), scope, redirect)
        .also { it.resume(redirect.consume()) }
}

internal fun <S : ConnectedSession> browserSignInHolder(
    platform: BrowserConnectPlatform<S>,
    scope: CoroutineScope,
    redirect: BrowserOAuthRedirect,
): SignInHolder<S> = SignInHolder(platform, scope, OAUTH_CLIENT_ID, redirect::authorize)

internal class BrowserConnectPlatform<S : ConnectedSession>(
    private val engineFactory: () -> HttpClientEngine,
    private val credentials: BrowserCredentialStore,
    override val logger: (String) -> Unit,
    private val sessionOpener: SessionOpener<S>,
    override val ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val delayMillis: suspend (Long) -> Unit = { delay(it) },
    private val clearHistory: suspend (String) -> Unit = ::clearBrowserHistory,
    private val display: BrowserDisplay = BrowserDisplay(WebStorage("localStorage")),
) : ConnectPlatform<S> {
    override val secretStore: SecretStore get() = credentials
    override val credentialChoice: CredentialChoice get() = credentials
    override val deviceName: String get() = "this browser"

    override fun clientFor(
        key: String,
        oauth: Boolean,
    ): IntervalsClient = IntervalsClient(engineFactory(), ApiCredentials(key, oauth), IntervalsClient.BASE_URL, delayMillis, logger)

    override fun openSession(
        client: IntervalsClient,
        ownerId: String,
        athleteIds: List<String>,
        athleteName: (String) -> String,
    ): S = sessionOpener(client, ownerId, athleteIds, athleteName)

    override suspend fun loadAccount(): AppPreferences = credentials.loadAccount()

    override suspend fun updateAccount(transform: (AppPreferences) -> AppPreferences): AppPreferences = credentials.updateAccount(transform)

    /** Everything this browser keeps: the display choices, then the plan history and write recovery records. */
    override suspend fun clearAdditionalLocalData(ownerId: String) {
        display.clear()
        clearHistory(ownerId)
    }
}

private suspend fun clearBrowserHistory(ownerId: String) {
    val cleared =
        BrowserWriteGuard().runOrBusy(setOf(BrowserWriteResources.ownerLibrary(ownerId)), false) {
            deleteBrowserDatabase("runningcoach.preferences.$ownerId").await()
            true
        }
    check(cleared) { "Plan history is in use in another tab" }
}

private fun deleteBrowserDatabase(name: String): Promise<JsAny?> =
    js(
        """
        new Promise((resolve, reject) => {
            const request = indexedDB.deleteDatabase(name);
            request.onsuccess = () => resolve(null);
            request.onerror = () => reject(request.error);
        })
        """,
    )
