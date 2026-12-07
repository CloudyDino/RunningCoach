package com.runningcoach.web

import com.runningcoach.data.IntervalsJson
import com.runningcoach.data.KeyValueStore
import com.runningcoach.data.OAuthAuthorization
import com.runningcoach.oauth.authorizationCode
import com.runningcoach.oauth.newOAuthSecret
import com.runningcoach.oauth.oauthAuthorizeUrl
import com.runningcoach.oauth.pkceS256Challenge
import com.runningcoach.ui.OAuthRedirect
import io.ktor.http.decodeURLQueryComponent
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** The page's address: read it, rewrite it in history without loading, or navigate away. */
internal interface BrowserLocation {
    val href: String

    /** `history.replaceState`: changes the address and the current history entry, loads nothing. */
    fun replace(url: String)

    /** `location.assign`: leaves the page. */
    fun assign(url: String)
}

/** The real `window.location` and `window.history`. */
internal object WindowLocation : BrowserLocation {
    override val href: String get() = locationHref()

    override fun replace(url: String) = replaceHistory(url)

    override fun assign(url: String) = assignLocation(url)
}

private fun locationHref(): String = js("globalThis.location.href")

private fun replaceHistory(url: String): Unit = js("globalThis.history.replaceState(globalThis.history.state, '', url)")

private fun assignLocation(url: String): Unit = js("globalThis.location.assign(url)")

/**
 * The browser's OAuth redirect (authorization code with PKCE, public client, no secret). [start] keeps a fresh state and
 * verifier in the tab's [session] storage and leaves for intervals.icu; [consume], on the page it returns to, removes
 * the callback from the address bar and history at once, then takes that pending attempt out of storage, so a callback
 * can be used once only, and checks its state and age before anything is exchanged. Codes, states and verifiers never
 * reach a log, an export or any URL but the authorize request's challenge and state.
 */
internal class BrowserOAuthRedirect(
    private val session: KeyValueStore,
    private val location: BrowserLocation,
    private val now: () -> Instant = { Clock.System.now() },
    private val newSecret: () -> String = ::newOAuthSecret,
) {
    /**
     * Where intervals.icu returns to: this page's directory, so the app works from any path, including the Pages
     * subpath `https://cloudydino.github.io/RunningCoach/`, the address registered for the public client.
     */
    fun redirectUri(): String {
        val page = location.href.substringBefore('#').substringBefore('?')
        val pathStart = page.indexOf('/', page.indexOf("://") + 3)
        return if (pathStart < 0) "$page/" else page.substring(0, page.lastIndexOf('/') + 1)
    }

    /** [SignInHolder]'s authorize step in the browser: it leaves the page, so it never returns. */
    suspend fun authorize(clientId: String): OAuthAuthorization {
        start(clientId)
        awaitCancellation()
    }

    /** Saves a new single-use attempt, replacing any earlier one, and navigates to intervals.icu to approve it. */
    fun start(clientId: String) {
        val (verifier, state) =
            try {
                newSecret() to newSecret()
            } catch (e: Throwable) {
                throw IllegalStateException("This browser cannot create a secure sign-in request. Use an API key instead.", e)
            }
        val redirect = redirectUri()
        val pending = Pending(state, verifier, redirect, now().toEpochMilliseconds())
        try {
            session.set(PENDING_KEY, IntervalsJson.encodeToString(Pending.serializer(), pending))
        } catch (e: Throwable) {
            throw IllegalStateException("This browser blocked the storage sign-in needs. Allow site data, or use an API key.", e)
        }
        location.assign(oauthAuthorizeUrl(clientId, redirect, state, pkceS256Challenge(verifier)))
    }

    /**
     * What the current address brings back from intervals.icu: null when it carries no callback; otherwise the callback
     * is first removed from the address, and the pending attempt from storage, and the result is the checked code or
     * the reason it was refused. A callback seen again (back button, reload of an old address, another tab) finds no
     * pending attempt and is refused.
     */
    fun consume(): OAuthRedirect? {
        val href = location.href
        val fragment = href.substringAfter('#', "").let { if ('#' in href) "#$it" else "" }
        val beforeFragment = href.substringBefore('#')
        val base = beforeFragment.substringBefore('?')
        val pairs = beforeFragment.substringAfter('?', "").split('&').filter { it.isNotEmpty() }
        val callback = pairs.filter { decodeOrNull(it.substringBefore('=')) in CALLBACK_PARAMETERS }
        if (callback.none { decodeOrNull(it.substringBefore('=')) in TRIGGERS }) return null

        val kept = pairs - callback.toSet()
        location.replace(base + (if (kept.isEmpty()) "" else "?" + kept.joinToString("&")) + fragment)

        val pending =
            try {
                session.get(PENDING_KEY).also { session.remove(PENDING_KEY) }
            } catch (e: Throwable) {
                return OAuthRedirect.Refused("This browser blocked the storage sign-in needs. Allow site data, or use an API key.")
            }?.let(::decodePending) ?: return OAuthRedirect.Refused(STALE_MESSAGE)
        val age = now().toEpochMilliseconds() - pending.issuedAtMillis
        if (age < 0 || age > PENDING_LIFETIME.inWholeMilliseconds) return OAuthRedirect.Refused(EXPIRED_MESSAGE)
        if (pending.redirectUri != redirectUri()) return OAuthRedirect.Refused(STALE_MESSAGE)

        val parameters =
            callback
                .map { pair -> decodeOrNull(pair.substringBefore('=')) to decodeOrNull(pair.substringAfter('=', "")) }
                .takeIf { decoded -> decoded.all { it.first != null && it.second != null } }
                ?.groupBy({ it.first!! }, { it.second!! })
                ?: return OAuthRedirect.Refused(INVALID_MESSAGE)
        return try {
            OAuthRedirect.Authorized(OAuthAuthorization(authorizationCode(parameters, pending.state), pending.verifier))
        } catch (e: IllegalArgumentException) {
            OAuthRedirect.Refused(e.message ?: INVALID_MESSAGE)
        }
    }

    private fun decodePending(text: String): Pending? =
        try {
            IntervalsJson.decodeFromString(Pending.serializer(), text)
        } catch (e: IllegalArgumentException) {
            null
        }

    private fun decodeOrNull(text: String): String? =
        try {
            text.decodeURLQueryComponent(plusIsSpace = true)
        } catch (e: Exception) {
            null
        }

    /** One sign-in attempt; `toString()` reveals neither secret. */
    @Serializable
    private class Pending(
        val state: String,
        val verifier: String,
        val redirectUri: String,
        val issuedAtMillis: Long,
    ) {
        override fun toString(): String = "Pending(***)"
    }

    companion object {
        const val PENDING_KEY = "runningcoach.signin.oauth-pending"

        /** How long a started sign-in may take at intervals.icu, logging in included. */
        val PENDING_LIFETIME = 10.minutes

        /** The parameters intervals.icu may add to the redirect; all are removed from the address. */
        private val CALLBACK_PARAMETERS = setOf("code", "state", "error", "error_description", "error_uri", "iss")

        /** Any of these marks the address as an OAuth callback. */
        private val TRIGGERS = setOf("code", "state", "error")

        const val STALE_MESSAGE = "This sign-in response was already used or does not belong to this tab. Sign in again."
        const val EXPIRED_MESSAGE = "Sign-in took too long to complete. Sign in again."
        const val INVALID_MESSAGE = "Invalid sign-in response. Try again."
    }
}
