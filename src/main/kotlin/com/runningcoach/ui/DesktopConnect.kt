package com.runningcoach.ui

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.prefsIo
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.OAUTH_CLIENT_ID
import com.runningcoach.data.OAuthAuthorization
import com.runningcoach.data.SecretStore
import com.runningcoach.data.authorizeDesktopOAuth
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope

/** The desktop connect form's state: the shared [SignInState] holding an [AthleteSession]. */
typealias ConnectState = SignInState<AthleteSession>

/**
 * The desktop [SignInHolder]: the API key or OAuth token in the OS secret store, the ids in the preferences file, and
 * OAuth through a loopback redirect in the system browser.
 */
class ConnectHolder(
    services: AppServices,
    scope: CoroutineScope,
    oauthClientId: String = OAUTH_CLIENT_ID,
    authorizeOAuth: suspend (String) -> OAuthAuthorization = ::authorizeDesktopOAuth,
) : SignInHolder<AthleteSession>(DesktopConnectPlatform(services), scope, oauthClientId, authorizeOAuth) {
    companion object {
        const val ATHLETE_LOOKUP_DELAY_MS = SignInHolder.ATHLETE_LOOKUP_DELAY_MS

        internal const val UNREADABLE_KEY_MESSAGE = SignInHolder.UNREADABLE_KEY_MESSAGE
    }
}

private class DesktopConnectPlatform(
    private val services: AppServices,
) : ConnectPlatform<AthleteSession> {
    override val secretStore: SecretStore get() = services.secretStore
    override val ioDispatcher: CoroutineDispatcher get() = services.ioDispatcher
    override val logger: (String) -> Unit get() = services.logger

    override fun clientFor(
        key: String,
        oauth: Boolean,
    ): IntervalsClient = services.clientFor(key, oauth)

    override fun openSession(
        client: IntervalsClient,
        ownerId: String,
        athleteIds: List<String>,
        athleteName: (String) -> String,
    ): AthleteSession = AthleteSession(client, ownerId, athleteIds, services, athleteName = athleteName)

    override suspend fun loadAccount(): AppPreferences = services.prefsIo("read") { it.load() }

    override suspend fun updateAccount(transform: (AppPreferences) -> AppPreferences): AppPreferences =
        services.prefsIo("save") { it.update(transform) }
}

/** The desktop connect form, headed by the brand mark; keys and tokens live in the OS keychain. */
@Composable
fun ConnectScreen(
    holder: ConnectHolder,
    footer: (@Composable ColumnScope.() -> Unit)? = null,
) = ConnectScreen(
    holder,
    brand = { Brand() },
    keyHelp = "intervals.icu → Settings → Developer settings. Stored in your OS keychain, never in a file.",
    connectingHelp = "Complete sign-in in your browser.",
    footer = footer,
)
