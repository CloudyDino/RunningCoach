package com.runningcoach.web

import com.runningcoach.app.PreferencesException
import com.runningcoach.data.API_KEY_ACCOUNT
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserCredentialStore
import com.runningcoach.data.BrowserCredentialStore.Companion.ACCOUNT_KEY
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

    @Test
    fun byDefaultCredentialsAndAccountStayInTheTabSessionOnly() {
        store.write(API_KEY_ACCOUNT, "synthetic-key")
        store.updateAccount { account }

        assertFalse(store.remember)
        assertEquals("synthetic-key", store.read(API_KEY_ACCOUNT))
        assertEquals(account.copy(), store.loadAccount())
        assertTrue(persistent.entries.isEmpty(), "${persistent.entries.keys}")
        assertEquals("this tab's session storage", store.locationLabel)
        // A new tab, or the browser after closing the tab, starts with an empty session.
        val reopened = BrowserCredentialStore(FakeStorage(), persistent)
        assertNull(reopened.read(API_KEY_ACCOUNT))
        assertNull(reopened.loadAccount().ownerAthleteId)
    }

    @Test
    fun optingInCopiesTheSessionAndKeepsLaterWritesAcrossTabs() {
        store.write(OAUTH_TOKEN_ACCOUNT, "synthetic-token")
        store.updateAccount { account.copy(oauthSignIn = true) }

        store.setRemember(true)
        store.write(OAUTH_TOKEN_ACCOUNT, "synthetic-token-2")

        val reopened = BrowserCredentialStore(FakeStorage(), persistent)
        assertTrue(reopened.remember)
        assertEquals("synthetic-token-2", reopened.read(OAUTH_TOKEN_ACCOUNT))
        assertEquals("i1", reopened.loadAccount().ownerAthleteId)
        assertTrue(reopened.loadAccount().oauthSignIn)
    }

    @Test
    fun optingOutRemovesEveryRememberedCopyButKeepsThisTabSignedIn() {
        store.setRemember(true)
        store.write(API_KEY_ACCOUNT, "synthetic-key")
        store.updateAccount { account }

        store.setRemember(false)

        assertTrue(persistent.entries.isEmpty(), "${persistent.entries.keys}")
        assertEquals("synthetic-key", store.read(API_KEY_ACCOUNT))
        assertEquals("i1", store.loadAccount().ownerAthleteId)
    }

    @Test
    fun deletingACredentialClearsBothAreas() {
        store.setRemember(true)
        store.write(API_KEY_ACCOUNT, "synthetic-key")

        store.delete(API_KEY_ACCOUNT)

        assertNull(store.read(API_KEY_ACCOUNT))
        assertEquals(setOf(REMEMBER_KEY), persistent.entries.keys)
        assertFalse(session.entries.values.any { "synthetic" in it })
    }

    @Test
    fun aRememberedCopyIsIgnoredOnceTheChoiceIsGone() {
        persistent.entries[BrowserCredentialStore.secretKey(API_KEY_ACCOUNT)] = "synthetic-stale-key"

        assertNull(store.read(API_KEY_ACCOUNT))
    }

    @Test
    fun anAccountWithoutOwnerIsRemovedAndUnreadableAccountDataIsDropped() {
        store.setRemember(true)
        store.updateAccount { account }
        store.updateAccount { AppPreferences(display = it.display) }
        assertNull(session.entries[ACCOUNT_KEY])
        assertNull(persistent.entries[ACCOUNT_KEY])

        session.entries[ACCOUNT_KEY] = "{not json"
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
