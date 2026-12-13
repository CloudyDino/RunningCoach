package com.runningcoach.web

import com.runningcoach.data.API_KEY_ACCOUNT
import com.runningcoach.data.BrowserCredentialStore
import com.runningcoach.data.BrowserCredentialStore.Companion.RECORD_KEY
import com.runningcoach.data.BrowserCredentialStore.Companion.REMEMBER_KEY
import com.runningcoach.data.OAUTH_CLIENT_ID
import com.runningcoach.data.OAuthAuthorization
import com.runningcoach.oauth.OAUTH_SIGN_IN_EXPIRED
import com.runningcoach.testing.eventually
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.serveFetchWithClientEngine
import com.runningcoach.testing.upstream.FakeCredential
import com.runningcoach.testing.upstream.FakeIntervalsUpstream
import com.runningcoach.testing.upstream.FakeOAuthGrant
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.OAUTH_TOKEN_PATH
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.BLOCKING_RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.STRANGER
import com.runningcoach.ui.DisplayHolder
import com.runningcoach.ui.FormDisplay
import com.runningcoach.ui.OAuthRedirect
import com.runningcoach.ui.SignInHolder
import com.runningcoach.ui.Units
import com.runningcoach.ui.theme.ThemeMode
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Browser sign-in end to end: the shared holder on browser storage and redirect, the production client on the browser
 * engine, and the fake intervals.icu behind a network-blocked `fetch`. Every credential is synthetic.
 */
class BrowserSignInTest {
    @Test
    fun browserDisplayStorePersistsFormChoice() =
        runHarnessTest {
            val display = BrowserDisplay(FakeStorage())
            val store = BrowserDisplayStore(display)
            val holder = DisplayHolder(store, this)

            holder.setFormDisplay(FormDisplay.PERCENT_OF_FITNESS).join()

            assertEquals(FormDisplay.PERCENT_OF_FITNESS, store.load().formDisplay)
            assertEquals("PERCENT_OF_FITNESS", display.formDisplay().name)
        }

    private val pages = "https://cloudydino.github.io/RunningCoach/"
    private val freshToken = "synthetic-fresh-token-not-real"
    private val unknownId = "i999999"
    private val freshCredential = FakeCredential(freshToken, COACH, setOf(RUNNER, BLOCKING_RUNNER))

    /** One browser profile: [persistent] is its `localStorage`; each [tab] has its own `sessionStorage`. */
    private class Profile(
        val engine: () -> HttpClientEngine,
        val scope: CoroutineScope,
        val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ) {
        val persistent = FakeStorage()
        val logs = mutableListOf<String>()
        val secrets = ArrayDeque(listOf("synthetic-verifier", "synthetic-state"))
        var clearHistory: suspend (String) -> Unit = {}

        inner class Tab(
            href: String,
            val session: FakeStorage = FakeStorage(),
        ) {
            val location = FakeLocation(href)
            val redirect = BrowserOAuthRedirect(session, location, newSecret = { secrets.removeFirst() })
            val holder: SignInHolder<TestSession> =
                browserSignInHolder(
                    BrowserConnectPlatform(
                        engine,
                        BrowserCredentialStore(session, persistent),
                        { logs += it },
                        { client, owner, ids, _ -> TestSession(client, owner, ids) },
                        dispatcher,
                        clearHistory = { clearHistory(it) },
                        display = BrowserDisplay(persistent),
                    ),
                    scope,
                    redirect,
                )
        }

        fun tab(
            href: String,
            session: FakeStorage = FakeStorage(),
        ) = Tab(href, session)
    }

    private fun FakeIntervalsUpstream.grant(scope: String = FakeOAuthGrant("", "", "", freshCredential).scope) =
        edit { it.withOAuthGrant(FakeOAuthGrant(OAUTH_CLIENT_ID, "synthetic-code", "synthetic-verifier", freshCredential, scope)) }

    private fun FakeIntervalsUpstream.tokenRequests() = requests.filter { it.path == OAUTH_TOKEN_PATH }

    private fun FakeIntervalsUpstream.tokenRevoked() = state.credentials.none { it.secret == freshToken }

    @Test
    fun historyRemovalFailureIsReportedAfterDisconnect() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            upstream.serveFetchWithClientEngine { engine ->
                val profile = Profile(engine, this)
                profile.clearHistory = { throw IllegalStateException("synthetic storage failure") }
                val tab = profile.tab(pages)
                tab.holder.onApiKey(API_KEY)
                tab.holder.onOwnId(COACH)
                tab.holder.save().join()
                assertNotNull(tab.holder.state.value.session)
                tab.holder.logout(clearLocalData = true).join()
                assertNull(tab.holder.state.value.session)
                assertEquals(
                    "Could not remove browser plan history. Close other tabs and try again.",
                    tab.holder.state.value.error,
                )
            }
        }

    @Test
    fun removingLocalDataReturnsTheDisplaySettingsToTheirDefaults() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            upstream.serveFetchWithClientEngine { engine ->
                val profile = Profile(engine, this)
                val display = BrowserDisplay(profile.persistent)
                display.saveUnits(Units.KILOMETRES)
                display.saveTheme(ThemeMode.DARK)
                display.saveFormDisplay(FormDisplay.PERCENT_OF_FITNESS)
                val tab = profile.tab(pages)
                tab.holder.onApiKey(API_KEY)
                tab.holder.onOwnId(COACH)
                tab.holder.save().join()
                tab.holder.logout(clearLocalData = false).join()
                assertEquals(Units.KILOMETRES, display.units())
                assertEquals(ThemeMode.DARK, display.theme())
                assertEquals(FormDisplay.PERCENT_OF_FITNESS, display.formDisplay())
                tab.holder.onApiKey(API_KEY)
                tab.holder.save().join()
                assertNotNull(tab.holder.state.value.session)
                tab.holder.logout(clearLocalData = true).join()
                assertNull(tab.holder.state.value.session)
                assertNull(tab.holder.state.value.error)
                assertNull(display.units())
                assertEquals(ThemeMode.SYSTEM, display.theme())
                assertEquals(FormDisplay.FOLLOW_INTERVALS, display.formDisplay())
            }
        }

    /** Starts sign-in in one tab and returns the tab intervals.icu redirects back to, the same tab's storage kept. */
    private suspend fun Profile.returnFromIntervals(query: String = "code=synthetic-code&state=synthetic-state"): Profile.Tab {
        val leaving = tab(pages)
        val waiting = leaving.holder.signInOAuth()
        assertTrue(eventually { leaving.location.assigned.isNotEmpty() })
        assertTrue(
            leaving.location.assigned
                .single()
                .startsWith("https://intervals.icu/oauth/authorize?"),
        )
        assertTrue(leaving.holder.state.value.oauthConnecting)
        waiting.cancel() // The page unloads.
        return tab("$pages?$query#/calendar", leaving.session)
    }

    @Test
    fun apiKeySignInUsesBasicAuthAndIsForgottenWhenTheTabCloses() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            upstream.serveFetchWithClientEngine { engine ->
                val profile = Profile(engine, this)
                val tab = profile.tab(pages)
                tab.holder.restore().join()
                tab.holder.onApiKey(API_KEY)
                tab.holder.onOwnId(COACH)
                tab.holder.save().join()

                val session = assertNotNull(tab.holder.state.value.session, tab.holder.state.value.error)
                assertFalse(tab.holder.state.value.oauth)
                assertEquals(SyntheticIntervals.apiKeyCredential.authorization, upstream.requests.last().header("Authorization"))
                assertTrue(API_KEY in tab.session.entries.getValue(RECORD_KEY))
                assertTrue(profile.persistent.entries.isEmpty())
                assertTrue(profile.logs.none { API_KEY in it })

                val reopened = profile.tab(pages)
                reopened.holder.restore().join()
                assertNull(reopened.holder.state.value.session)
                assertEquals("", reopened.holder.state.value.ownIdInput)
                session.close()
            }
        }

    @Test
    fun aRememberedSignInRestoresInANewTabUntilDisconnectClearsBothAreas() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            upstream.serveFetchWithClientEngine { engine ->
                val profile = Profile(engine, this)
                val tab = profile.tab(pages)
                tab.holder.restore().join()
                tab.holder.setRememberCredentials(true).join()
                assertTrue(tab.holder.state.value.rememberCredentials)
                tab.holder.onApiKey(API_KEY)
                tab.holder.onOwnId(COACH)
                tab.holder.save().join()
                tab.holder.state.value.session
                    ?.close()
                val sent = upstream.requests.size

                val reopened = profile.tab(pages)
                assertTrue(reopened.holder.state.value.rememberCredentials)
                reopened.holder.restore().join()
                assertNotNull(reopened.holder.state.value.session)
                assertEquals(sent, upstream.requests.size, "restoring sends nothing")

                reopened.holder.logout(clearLocalData = true).join()
                assertNull(reopened.holder.state.value.session)
                assertFalse(reopened.holder.state.value.rememberCredentials)
                assertTrue(profile.persistent.entries.isEmpty(), "${profile.persistent.entries.keys}")
                assertTrue(reopened.session.entries.isEmpty(), "${reopened.session.entries.keys}")
            }
        }

    @Test
    fun uncheckingRememberInOneTabLeavesNothingForTheNextTab() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            upstream.serveFetchWithClientEngine { engine ->
                val profile = Profile(engine, this)
                val first = profile.tab(pages)
                first.holder.setRememberCredentials(true).join()
                first.holder.onApiKey(API_KEY)
                first.holder.onOwnId(COACH)
                first.holder.save().join()
                val second = profile.tab(pages)
                second.holder.restore().join()
                assertNotNull(second.holder.state.value.session, "remembered before unticking")

                first.holder.setRememberCredentials(false).join()

                assertFalse(first.holder.state.value.rememberCredentials)
                assertNotNull(first.holder.state.value.session, "this tab stays signed in until it closes")
                assertTrue(profile.persistent.entries.isEmpty(), "${profile.persistent.entries.keys}")
                val third = profile.tab(pages)
                assertFalse(third.holder.state.value.rememberCredentials)
                third.holder.restore().join()
                assertNull(third.holder.state.value.session)
                assertEquals("", third.holder.state.value.ownIdInput)
                listOf(first, second).forEach {
                    it.holder.state.value.session
                        ?.close()
                }
            }
        }

    @Test
    fun tickingRememberAfterAKeepAthletesSignOutStoresNoAccount() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            upstream.serveFetchWithClientEngine { engine ->
                val profile = Profile(engine, this)
                val tab = profile.tab(pages)
                tab.holder.onApiKey(API_KEY)
                tab.holder.onOwnId(COACH)
                tab.holder.save().join()
                tab.holder.logout(clearLocalData = false).join()
                assertEquals(COACH, tab.holder.state.value.ownIdInput)

                tab.holder.setRememberCredentials(true).join()

                val remembered = profile.persistent.entries[RECORD_KEY].orEmpty()
                assertFalse(COACH in remembered || "Synthetic Coach" in remembered || API_KEY in remembered, remembered)
                val nextTab = profile.tab(pages)
                nextTab.holder.restore().join()
                assertNull(nextTab.holder.state.value.session)
                assertEquals("", nextTab.holder.state.value.ownIdInput)
            }
        }

    @Test
    fun aKeyReplaceWhoseAccountSaveFailsKeepsTheCurrentKeyAfterAReload() =
        runHarnessTest {
            val newKey = "synthetic-new-key-not-real"
            val upstream =
                SyntheticIntervals.upstream().apply {
                    edit { it.withCredential(FakeCredential(newKey, COACH, setOf(RUNNER, BLOCKING_RUNNER))) }
                }
            upstream.serveFetchWithClientEngine { engine ->
                val profile = Profile(engine, this)
                val tab = profile.tab(pages)
                tab.holder.onApiKey(API_KEY)
                tab.holder.onOwnId(COACH)
                tab.holder.save().join()
                tab.session.failWrite = { "\"secret\":{\"account\":\"$API_KEY_ACCOUNT\",\"value\":\"$newKey\"" in it }

                tab.holder.replaceKey(newKey).join()

                val error =
                    tab.holder.state.value.keyError
                        .orEmpty()
                assertTrue("The current key is kept." in error, error)
                assertFalse("Could not save the API key" in error, "the key itself was stored as pending: $error")
                assertEquals(1, tab.session.rejected.size, "only the account save, confirming the new key, was refused")
                assertTrue("\"ownerId\":\"$COACH\"" in tab.session.rejected.single())
                tab.session.failWrite = { false }
                tab.holder.state.value.session
                    ?.close()
                val reloaded = profile.tab(pages, tab.session)
                reloaded.holder.restore().join()
                assertEquals(
                    COACH,
                    reloaded.holder.state.value.session
                        ?.ownerId,
                )
                reloaded.holder.refreshNames().join()
                assertEquals(SyntheticIntervals.apiKeyCredential.authorization, upstream.requests.last().header("Authorization"))
                reloaded.holder.state.value.session
                    ?.close()
            }
        }

    @Test
    fun aReloadAfterAnotherTabRemembersADifferentAccountStaysSignedOut() =
        runHarnessTest {
            val other = "synthetic-other-key-not-real"
            val upstream = SyntheticIntervals.upstream().apply { edit { it.withCredential(FakeCredential(other, RUNNER, emptySet())) } }
            upstream.serveFetchWithClientEngine { engine ->
                val profile = Profile(engine, this)
                val first = profile.tab(pages)
                first.holder.onApiKey(API_KEY)
                first.holder.onOwnId(COACH)
                first.holder.save().join()
                first.holder.logout(clearLocalData = false).join()

                val second = profile.tab(pages)
                second.holder.setRememberCredentials(true).join()
                second.holder.onApiKey(other)
                second.holder.onOwnId(RUNNER)
                second.holder.save().join()
                assertNotNull(second.holder.state.value.session)
                val sent = upstream.requests.size

                val reloaded = profile.tab(pages, first.session)
                reloaded.holder.restore().join()
                reloaded.holder.refreshNames().join()

                assertNull(reloaded.holder.state.value.session, "never pairs $COACH with $RUNNER's remembered key")
                assertEquals(COACH, reloaded.holder.state.value.ownIdInput)
                assertEquals(sent, upstream.requests.size)
                val nextTab = profile.tab(pages)
                nextTab.holder.restore().join()
                assertEquals(
                    RUNNER,
                    nextTab.holder.state.value.session
                        ?.ownerId,
                )
                listOf(second, nextTab).forEach {
                    it.holder.state.value.session
                        ?.close()
                }
            }
        }

    @Test
    fun theOAuthRedirectIsExchangedOnceWithBearerAuthAndLeavesNoSecretBehind() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream().apply { grant() }
            upstream.serveFetchWithClientEngine { engine ->
                val profile = Profile(engine, this)
                val back = profile.returnFromIntervals()
                back.holder.resume(back.redirect.consume()).join()

                val state = back.holder.state.value
                val session = assertNotNull(state.session, state.error)
                assertTrue(state.oauth)
                assertEquals(listOf("$pages#/calendar"), back.location.replaced)
                val exchange = upstream.tokenRequests().single()
                assertEquals("client_id=2225&code=synthetic-code&code_verifier=synthetic-verifier", exchange.body)
                assertNull(exchange.header("Authorization"))
                assertEquals("Bearer $freshToken", upstream.requests.last().header("Authorization"))
                assertTrue(freshToken in back.session.entries.getValue(RECORD_KEY))
                assertNull(back.session.entries[BrowserOAuthRedirect.PENDING_KEY])
                assertTrue(profile.persistent.entries.isEmpty())
                val leaked = listOf("synthetic-code", "synthetic-verifier", "synthetic-state", freshToken)
                assertTrue(profile.logs.none { log -> leaked.any { it in log } }, "${profile.logs}")
                session.close()
            }
        }

    @Test
    fun aReplayedCallbackNeverExchangesAgain() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream().apply { grant() }
            upstream.serveFetchWithClientEngine { engine ->
                val profile = Profile(engine, this)
                val back = profile.returnFromIntervals()
                back.holder.resume(back.redirect.consume()).join()
                back.holder.state.value.session
                    ?.close()

                // Back button or reload of the old address, in the same tab: the saved sign-in is restored instead.
                val replay = profile.tab("$pages?code=synthetic-code&state=synthetic-state", back.session)
                replay.holder.resume(replay.redirect.consume()).join()
                assertNotNull(replay.holder.state.value.session)
                assertNull(replay.holder.state.value.error)
                replay.holder.state.value.session
                    ?.close()

                // The same address in a new tab has nothing to restore, and says why.
                val other = profile.tab("$pages?code=synthetic-code&state=synthetic-state")
                other.holder.resume(other.redirect.consume()).join()
                assertNull(other.holder.state.value.session)
                assertEquals(BrowserOAuthRedirect.STALE_MESSAGE, other.holder.state.value.error)
                assertEquals(listOf(pages), other.location.replaced)
                assertEquals(1, upstream.tokenRequests().size)
            }
        }

    @Test
    fun aMismatchedStateSendsNoTokenRequest() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream().apply { grant() }
            upstream.serveFetchWithClientEngine { engine ->
                val back = Profile(engine, this).returnFromIntervals("code=synthetic-code&state=forged")
                back.holder.resume(back.redirect.consume()).join()

                assertNull(back.holder.state.value.session)
                assertEquals("Sign-in state did not match. Try again.", back.holder.state.value.error)
                assertTrue(upstream.tokenRequests().isEmpty())
                assertEquals(listOf("$pages#/calendar"), back.location.replaced)
            }
        }

    @Test
    fun aDeclinedApprovalIsExplained() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            upstream.serveFetchWithClientEngine { engine ->
                val back = Profile(engine, this).returnFromIntervals("error=access_denied&state=synthetic-state")
                back.holder.resume(back.redirect.consume()).join()

                assertEquals("Sign-in was declined.", back.holder.state.value.error)
                assertTrue(upstream.requests.isEmpty())
            }
        }

    @Test
    fun aStalledTokenExchangeTimesOutAndSavesNothing() =
        runTest {
            val upstream = SyntheticIntervals.upstream().apply { grant() }
            upstream.script(route = OAUTH_TOKEN_PATH, behavior = Faults.hang())
            upstream.serveFetchWithClientEngine { engine ->
                val profile = Profile(engine, backgroundScope, StandardTestDispatcher(testScheduler))
                val tab = profile.tab(pages)
                tab.holder.finishOAuth(OAuthAuthorization("synthetic-code", "synthetic-verifier")).join()

                assertEquals("Sign-in timed out while exchanging the authorization code.", tab.holder.state.value.error)
                assertFalse(tab.holder.state.value.oauthConnecting)
                assertNull(tab.holder.state.value.session)
                assertTrue(tab.session.entries.isEmpty())
            }
        }

    @Test
    fun aTokenThatCannotBeUsedIsRevokedAndNeverStored() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream().apply { grant(scope = "ACTIVITY:READ") }
            upstream.serveFetchWithClientEngine { engine ->
                val tab = Profile(engine, this).tab(pages)
                tab.holder.finishOAuth(OAuthAuthorization("synthetic-code", "synthetic-verifier")).join()

                assertTrue(
                    "permissions" in
                        tab.holder.state.value.error
                            .orEmpty(),
                )
                assertNull(tab.holder.state.value.session)
                assertTrue(upstream.tokenRevoked())
                assertEquals("Bearer $freshToken", upstream.requests.last().header("Authorization"))
                assertTrue(tab.session.entries.isEmpty())
            }
        }

    @Test
    fun aTokenIssuedAsTheUserCancelsIsRevokedInsteadOfSaved() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream().apply { grant() }
            val entered = CompletableDeferred<Unit>()
            upstream.script("GET", "/athlete/$COACH", behavior = Faults.pause(entered, CompletableDeferred<Unit>()))
            upstream.serveFetchWithClientEngine { engine ->
                val tab = Profile(engine, this).tab(pages)
                val signIn = tab.holder.finishOAuth(OAuthAuthorization("synthetic-code", "synthetic-verifier"))
                entered.await()

                tab.holder.cancelOAuth()
                signIn.join()

                assertTrue(upstream.tokenRevoked())
                assertNull(tab.holder.state.value.session)
                assertFalse(tab.holder.state.value.oauthConnecting)
                assertTrue(tab.session.entries.isEmpty())
            }
        }

    @Test
    fun anOwnerTheNewTokenCannotReadIsReportedAndTheTokenRevoked() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream().apply { grant() }
            upstream.script("GET", "/athlete/$COACH", behavior = Faults.forbidden())
            upstream.serveFetchWithClientEngine { engine ->
                val tab = Profile(engine, this).tab(pages)
                tab.holder.finishOAuth(OAuthAuthorization("synthetic-code", "synthetic-verifier")).join()

                assertEquals(
                    "intervals.icu refused the signed-in account (HTTP 403). Try again, or use an API key.",
                    tab.holder.state.value.error,
                )
                assertTrue(upstream.tokenRevoked())
                assertNull(tab.holder.state.value.oauthRevokeWarning)
            }
        }

    @Test
    fun oauthRefusalsDistinguishCoachedAthletesUnknownIdsAndARevokedSignIn() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream().apply { grant() }
            upstream.script("GET", "/athlete/$unknownId", behavior = Faults.notFound())
            upstream.serveFetchWithClientEngine { engine ->
                val holder = Profile(engine, this).tab(pages).holder
                holder.finishOAuth(OAuthAuthorization("synthetic-code", "synthetic-verifier")).join()
                val session = assertNotNull(holder.state.value.session)

                suspend fun add(id: String): String? {
                    holder.onAddAthleteInput(id).cancel()
                    holder.addCoached().join()
                    return holder.state.value.athleteError
                }
                assertEquals(
                    "intervals.icu refused athlete $BLOCKING_RUNNER (HTTP 403). Ask them to allow their coach's apps to access " +
                        "their data in Settings → Apps.",
                    add(BLOCKING_RUNNER),
                )
                assertEquals(
                    "intervals.icu refused athlete id $unknownId (HTTP 404). Check the id, or that this sign-in can read that athlete.",
                    add(unknownId),
                )
                upstream.edit { state -> state.copy(credentials = state.credentials.filterNot { it.secret == freshToken }) }
                assertEquals(OAUTH_SIGN_IN_EXPIRED, add(RUNNER))
                session.close()
            }
        }

    @Test
    fun anApiKeyRefusalNamesTheKey() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            upstream.serveFetchWithClientEngine { engine ->
                val holder = Profile(engine, this).tab(pages).holder
                holder.onApiKey(API_KEY)
                holder.onOwnId(COACH)
                holder.save().join()
                holder.onAddAthleteInput(STRANGER).cancel()
                holder.addCoached().join()

                assertEquals(
                    "intervals.icu refused athlete id $STRANGER (HTTP 403). Check the id, or that this key can read that athlete.",
                    holder.state.value.athleteError,
                )
                holder.state.value.session
                    ?.close()
            }
        }

    @Test
    fun disconnectRemovesTheTokenEvenWhenRevocationFailsAndSaysSo() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream().apply { grant() }
            upstream.script("DELETE", "/disconnect-app", behavior = Faults.serverError(500))
            upstream.serveFetchWithClientEngine { engine ->
                val profile = Profile(engine, this)
                val tab = profile.tab(pages)
                tab.holder.setRememberCredentials(true).join()
                tab.holder.finishOAuth(OAuthAuthorization("synthetic-code", "synthetic-verifier")).join()
                assertNotNull(tab.holder.state.value.session)

                tab.holder.logout(clearLocalData = false).join()

                assertNull(tab.holder.state.value.session)
                val error =
                    tab.holder.state.value.error
                        .orEmpty()
                assertTrue("Token removed from this browser" in error && "Settings → Apps" in error, error)
                assertFalse(upstream.tokenRevoked())
                assertFalse(
                    tab.session.entries.values
                        .any { freshToken in it },
                )
                val remembered = profile.persistent.entries.getValue(RECORD_KEY)
                assertFalse(
                    freshToken in remembered || COACH in remembered,
                    "signed out, nothing identifies the account: $remembered",
                )
                assertEquals("true", profile.persistent.entries[REMEMBER_KEY], "keeping local data keeps the choice")
                assertEquals(COACH, tab.holder.state.value.ownIdInput, "this tab still prefills the form")
                val nextTab = profile.tab(pages)
                nextTab.holder.restore().join()
                assertNull(nextTab.holder.state.value.session)
                assertEquals("", nextTab.holder.state.value.ownIdInput)
            }
        }

    @Test
    fun blockedBrowserStorageConnectsNothing() =
        runHarnessTest {
            val upstream = SyntheticIntervals.upstream()
            upstream.serveFetchWithClientEngine { engine ->
                val tab = Profile(engine, this).tab(pages)
                tab.session.failing = true
                tab.holder.onApiKey(API_KEY)
                tab.holder.onOwnId(COACH)
                tab.holder.save().join()

                assertNull(tab.holder.state.value.session)
                assertTrue(
                    "Browser storage is unavailable" in
                        tab.holder.state.value.error
                            .orEmpty(),
                )
                assertIs<OAuthRedirect.Refused>(
                    Profile(engine, this).tab("$pages?code=c&state=s", tab.session).redirect.consume(),
                )
            }
        }
}
