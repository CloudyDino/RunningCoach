package com.runningcoach.web

import com.runningcoach.data.OAUTH_CLIENT_ID
import com.runningcoach.oauth.pkceS256Challenge
import com.runningcoach.ui.OAuthRedirect
import com.runningcoach.web.BrowserOAuthRedirect.Companion.PENDING_KEY
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class BrowserOAuthRedirectTest {
    private val pages = "https://cloudydino.github.io/RunningCoach/"
    private val session = FakeStorage()
    private var clock = Instant.parse("2026-12-07T12:00:00Z")
    private val secrets = ArrayDeque(listOf("synthetic-verifier", "synthetic-state", "synthetic-verifier-2", "synthetic-state-2"))

    private fun redirect(location: FakeLocation) = BrowserOAuthRedirect(session, location, { clock }, { secrets.removeFirst() })

    private fun started(href: String = pages): BrowserOAuthRedirect = redirect(FakeLocation(href)).also { it.start(OAUTH_CLIENT_ID) }

    private fun callback(
        query: String,
        page: String = pages,
    ) = redirect(FakeLocation("$page?$query"))

    @Test
    fun startKeepsTheVerifierInSessionStorageAndSendsOnlyItsChallenge() {
        val location = FakeLocation("${pages}index.html#/calendar")
        redirect(location).start(OAUTH_CLIENT_ID)

        val url = location.assigned.single()
        assertTrue(url.startsWith("https://intervals.icu/oauth/authorize?client_id=2225&"), url)
        assertTrue("redirect_uri=https%3A%2F%2Fcloudydino.github.io%2FRunningCoach%2F&" in url, url)
        assertTrue("state=synthetic-state&" in url && "code_challenge=${pkceS256Challenge("synthetic-verifier")}&" in url, url)
        assertFalse("synthetic-verifier" in url)
        assertTrue("synthetic-verifier" in session.entries.getValue(PENDING_KEY))
    }

    @Test
    fun theRedirectAddressIsThisPagesDirectoryOnAnyPath() {
        assertEquals(pages, redirect(FakeLocation("${pages}index.html?x=1#/a")).redirectUri())
        assertEquals(pages, redirect(FakeLocation(pages)).redirectUri())
        assertEquals("http://localhost:8080/", redirect(FakeLocation("http://localhost:8080")).redirectUri())
        assertEquals("http://localhost:8080/", redirect(FakeLocation("http://localhost:8080/index.html")).redirectUri())
    }

    @Test
    fun aMatchingCallbackIsExchangedOnceAndRemovedFromTheAddressFirst() {
        started()
        val location = FakeLocation("$pages?view=plan&code=synthetic-code&state=synthetic-state&iss=x#/calendar")

        val result = assertIs<OAuthRedirect.Authorized>(redirect(location).consume())

        assertEquals("synthetic-code", result.authorization.code)
        assertEquals("synthetic-verifier", result.authorization.verifier)
        assertEquals(listOf("$pages?view=plan#/calendar"), location.replaced)
        assertNull(session.entries[PENDING_KEY])
        assertFalse("synthetic" in result.toString())
    }

    @Test
    fun aReplayedCallbackFindsNoPendingAttempt() {
        started()
        assertIs<OAuthRedirect.Authorized>(callback("code=synthetic-code&state=synthetic-state").consume())

        val replay = FakeLocation("$pages?code=synthetic-code&state=synthetic-state")
        val refused = assertIs<OAuthRedirect.Refused>(redirect(replay).consume())

        assertEquals(BrowserOAuthRedirect.STALE_MESSAGE, refused.message)
        assertEquals(listOf(pages), replay.replaced)
    }

    @Test
    fun aMismatchedStateIsRefusedAndStillUsesUpTheAttempt() {
        started()
        val refused = assertIs<OAuthRedirect.Refused>(callback("code=synthetic-code&state=forged").consume())

        assertEquals("Sign-in state did not match. Try again.", refused.message)
        assertNull(session.entries[PENDING_KEY])
        assertIs<OAuthRedirect.Refused>(callback("code=synthetic-code&state=synthetic-state").consume())
    }

    @Test
    fun deniedAndFailedApprovalsAreExplainedOnlyWithTheirOwnState() {
        started()
        assertEquals(
            "Sign-in was declined.",
            assertIs<OAuthRedirect.Refused>(callback("error=access_denied&state=synthetic-state").consume()).message,
        )
        started()
        assertEquals(
            "Sign-in failed at intervals.icu.",
            assertIs<OAuthRedirect.Refused>(callback("error=server_error&error_description=x+y&state=synthetic-state-2").consume()).message,
        )
    }

    @Test
    fun anAttemptOlderThanItsLifetimeIsRefused() {
        started()
        clock += BrowserOAuthRedirect.PENDING_LIFETIME + 1.seconds

        val refused = assertIs<OAuthRedirect.Refused>(callback("code=synthetic-code&state=synthetic-state").consume())

        assertEquals(BrowserOAuthRedirect.EXPIRED_MESSAGE, refused.message)
    }

    @Test
    fun aCallbackForAnotherPageOfTheOriginIsRefused() {
        started()
        val refused =
            assertIs<OAuthRedirect.Refused>(
                callback("code=synthetic-code&state=synthetic-state", "https://cloudydino.github.io/another-page/").consume(),
            )
        assertEquals(BrowserOAuthRedirect.STALE_MESSAGE, refused.message)
    }

    @Test
    fun malformedOrRepeatedParametersAreRefused() {
        started()
        assertEquals(
            BrowserOAuthRedirect.INVALID_MESSAGE,
            assertIs<OAuthRedirect.Refused>(callback("code=%zz&state=synthetic-state").consume()).message,
        )
        started()
        assertIs<OAuthRedirect.Refused>(callback("code=a&code=b&state=synthetic-state-2").consume())
    }

    @Test
    fun anAddressWithoutCallbackIsLeftAlone() {
        started()
        val location = FakeLocation("$pages?codex=1&view=plan#/x")

        assertNull(redirect(location).consume())
        assertTrue(location.replaced.isEmpty())
        assertTrue(PENDING_KEY in session.entries)
    }

    @Test
    fun blockedStorageStopsSignInBeforeLeavingThePage() {
        session.failing = true
        val location = FakeLocation(pages)

        val error = assertFailsWith<IllegalStateException> { redirect(location).start(OAUTH_CLIENT_ID) }

        assertTrue("API key" in error.message.orEmpty())
        assertTrue(location.assigned.isEmpty())
        val refused = assertIs<OAuthRedirect.Refused>(callback("code=synthetic-code&state=synthetic-state").consume())
        assertTrue("storage" in refused.message)
    }
}
