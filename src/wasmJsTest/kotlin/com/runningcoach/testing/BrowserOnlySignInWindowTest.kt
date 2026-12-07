package com.runningcoach.testing

import com.runningcoach.data.WebStorage
import com.runningcoach.ui.OAuthRedirect
import com.runningcoach.web.BrowserOAuthRedirect
import com.runningcoach.web.WindowLocation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The real `sessionStorage`, `localStorage`, `location` and `history` behind browser sign-in; Chrome only. */
class BrowserOnlySignInWindowTest {
    @Test
    fun webStorageAreasReadWriteAndRemove() {
        for (area in listOf("sessionStorage", "localStorage")) {
            val storage = WebStorage(area)
            val key = "runningcoach.test.$area"
            try {
                assertNull(storage.get(key))
                storage.set(key, "synthetic-value")
                assertEquals("synthetic-value", storage.get(key))
            } finally {
                storage.remove(key)
            }
            assertNull(storage.get(key))
        }
    }

    @Test
    fun aCallbackIsRemovedFromTheRealAddressAndHistoryEntry() {
        val original = WindowLocation.href
        val page = original.substringBefore('#').substringBefore('?')
        try {
            WindowLocation.replace("$page?keep=1&code=synthetic-code&state=synthetic-state#/calendar")
            val entries = historyLength()
            val redirect = BrowserOAuthRedirect(WebStorage("sessionStorage"), WindowLocation)

            assertIs<OAuthRedirect.Refused>(redirect.consume())

            assertEquals("$page?keep=1#/calendar", WindowLocation.href)
            assertEquals(entries, historyLength(), "the callback entry is rewritten, not followed by a new one")
            assertTrue(redirect.redirectUri().endsWith("/"))
        } finally {
            WindowLocation.replace(original)
        }
    }
}

private fun historyLength(): Int = js("globalThis.history.length")
