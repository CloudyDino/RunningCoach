package com.runningcoach.web

import com.runningcoach.app.PreferencesException
import com.runningcoach.data.API_KEY_ACCOUNT
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserCredentialStore
import com.runningcoach.data.BrowserCredentialStore.Companion.RECORD_KEY
import com.runningcoach.data.BrowserCredentialStore.Companion.REMEMBER_KEY
import com.runningcoach.data.OAUTH_TOKEN_ACCOUNT
import com.runningcoach.data.SecretStoreException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrowserCredentialStoreTest {
    private val session = FakeStorage()
    private val persistent = FakeStorage()
    private val store = BrowserCredentialStore(session, persistent)
    private val account = AppPreferences(ownerAthleteId = "i1", coachedAthleteIds = listOf("i2"), athleteNames = mapOf("i2" to "Runner"))

    /** Saves [secret] and confirms it for [owner], as a connect does. */
    private fun BrowserCredentialStore.signIn(
        secret: String,
        owner: AppPreferences = account,
        kind: String = API_KEY_ACCOUNT,
    ) {
        write(kind, secret)
        updateAccount { owner.copy(oauthSignIn = kind == OAUTH_TOKEN_ACCOUNT) }
    }

    @Test
    fun byDefaultCredentialsAndAccountStayInTheTabSessionOnly() {
        store.signIn("synthetic-key")

        assertFalse(store.remember)
        assertEquals("synthetic-key", store.read(API_KEY_ACCOUNT))
        assertEquals(account, store.loadAccount())
        assertTrue(persistent.entries.isEmpty(), "${persistent.entries.keys}")
        assertEquals("this tab's session storage", store.locationLabel)
        // A new tab, or the browser after closing the tab, starts with an empty session.
        val reopened = BrowserCredentialStore(FakeStorage(), persistent)
        assertNull(reopened.read(API_KEY_ACCOUNT))
        assertNull(reopened.loadAccount().ownerAthleteId)
    }

    @Test
    fun aCredentialIsUnusableUntilConfirmedForItsOwner() {
        store.updateAccount { account }
        store.write(API_KEY_ACCOUNT, "synthetic-key")

        assertNull(store.read(API_KEY_ACCOUNT), "an unconfirmed credential is never paired with the saved account")
        store.updateAccount { it }
        assertEquals("synthetic-key", store.read(API_KEY_ACCOUNT))
        assertNull(store.read(OAUTH_TOKEN_ACCOUNT))
    }

    @Test
    fun optingInCopiesTheSessionAndKeepsLaterWritesAcrossTabs() {
        store.signIn("synthetic-token", kind = OAUTH_TOKEN_ACCOUNT)

        store.setRemember(true)
        store.signIn("synthetic-token-2", kind = OAUTH_TOKEN_ACCOUNT)

        val reopened = BrowserCredentialStore(FakeStorage(), persistent)
        assertTrue(reopened.remember)
        assertEquals("synthetic-token-2", reopened.read(OAUTH_TOKEN_ACCOUNT))
        assertEquals("i1", reopened.loadAccount().ownerAthleteId)
        assertTrue(reopened.loadAccount().oauthSignIn)
    }

    @Test
    fun optingOutRemovesEveryRememberedCopyButKeepsThisTabSignedIn() {
        store.setRemember(true)
        store.signIn("synthetic-key")

        store.setRemember(false)

        assertTrue(persistent.entries.isEmpty(), "${persistent.entries.keys}")
        assertEquals("synthetic-key", store.read(API_KEY_ACCOUNT))
        assertEquals("i1", store.loadAccount().ownerAthleteId)
    }

    @Test
    fun signingOutLeavesOnlyAthleteNamesRemembered() {
        store.setRemember(true)
        store.signIn("synthetic-key")

        store.delete(API_KEY_ACCOUNT)

        assertNull(store.read(API_KEY_ACCOUNT))
        assertEquals("i1", store.loadAccount().ownerAthleteId, "this tab keeps its ids to prefill the form")
        val remembered = persistent.entries.getValue(RECORD_KEY)
        assertFalse("synthetic" in remembered || "\"i1\"" in remembered || "ownerId\":\"" in remembered, remembered)
        assertTrue("Runner" in remembered)
        assertEquals("true", persistent.entries[REMEMBER_KEY])
        val nextTab = BrowserCredentialStore(FakeStorage(), persistent)
        assertNull(nextTab.loadAccount().ownerAthleteId)
        assertEquals(account.athleteNames, nextTab.loadAccount().athleteNames)
        assertFalse(session.entries.values.any { "synthetic" in it })
    }

    @Test
    fun aPendingCredentialIsNeverRemembered() {
        store.setRemember(true)
        store.signIn("synthetic-key")

        store.write(API_KEY_ACCOUNT, "synthetic-new-key")

        assertFalse("synthetic-new-key" in persistent.entries.getValue(RECORD_KEY))
        assertEquals("synthetic-key", BrowserCredentialStore(FakeStorage(), persistent).read(API_KEY_ACCOUNT))
        store.updateAccount { it }
        assertTrue("synthetic-new-key" in persistent.entries.getValue(RECORD_KEY))
    }

    @Test
    fun aCredentialPutBackAfterAFailedAccountSaveKeepsWorking() {
        store.signIn("synthetic-key")
        store.write(API_KEY_ACCOUNT, "synthetic-new-key")
        // The account save failed, so the connect puts the previous credential back.
        store.write(API_KEY_ACCOUNT, "synthetic-key")

        assertEquals("synthetic-key", BrowserCredentialStore(session, persistent).read(API_KEY_ACCOUNT))
        assertFalse(session.entries.values.any { "synthetic-new-key" in it })
    }

    @Test
    fun optingInWhileSignedOutRemembersOnlyCoachedAthletesNames() {
        store.signIn("synthetic-key", account.copy(athleteNames = account.athleteNames + ("i1" to "Owner Name")))
        store.delete(API_KEY_ACCOUNT)

        store.setRemember(true)

        val remembered = persistent.entries.getValue(RECORD_KEY)
        assertFalse("i1" in remembered || "Owner Name" in remembered || "synthetic" in remembered, remembered)
        assertTrue("Runner" in remembered)
        assertNull(BrowserCredentialStore(FakeStorage(), persistent).loadAccount().ownerAthleteId)
    }

    @Test
    fun aTabWithItsOwnSignedOutAccountNeverBorrowsAnotherAccountsRememberedKey() {
        store.signIn("synthetic-key-x")
        store.delete(API_KEY_ACCOUNT)
        val other = BrowserCredentialStore(FakeStorage(), persistent)
        other.setRemember(true)
        other.signIn("synthetic-key-y", AppPreferences(ownerAthleteId = "i9"))

        assertNull(store.read(API_KEY_ACCOUNT))
        assertEquals("i1", store.loadAccount().ownerAthleteId)
        assertEquals("synthetic-key-y", BrowserCredentialStore(FakeStorage(), persistent).read(API_KEY_ACCOUNT))
    }

    @Test
    fun removingTheAccountClearsBothAreasAndUnreadableDataReadsAsSignedOut() {
        store.setRemember(true)
        store.signIn("synthetic-key")
        store.updateAccount { AppPreferences(display = it.display) }
        assertNull(session.entries[RECORD_KEY])
        assertNull(persistent.entries[RECORD_KEY])

        session.entries[RECORD_KEY] = "{not json"
        assertNull(store.read(API_KEY_ACCOUNT))
        assertNull(store.loadAccount().ownerAthleteId)
        assertEquals("i1", store.updateAccount { it.copy(ownerAthleteId = "i1") }.ownerAthleteId)
    }

    @Test
    fun blockedStorageFailsWithoutRevealingSecretsAndNeverRemembers() {
        session.failing = true
        persistent.failing = true

        val write = assertFailsWith<SecretStoreException> { store.write(API_KEY_ACCOUNT, "synthetic-key") }
        assertFalse("synthetic" in write.message.orEmpty())
        assertFailsWith<SecretStoreException> { store.read(API_KEY_ACCOUNT) }
        assertFailsWith<SecretStoreException> { store.setRemember(true) }
        assertFailsWith<PreferencesException> { store.loadAccount() }
        assertFalse(store.remember)
    }
}
