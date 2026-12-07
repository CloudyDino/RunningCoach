package com.runningcoach.testing

import com.runningcoach.app.BrowserWriteResources
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.DisplayPrefs
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The harness's tabs and fault switches, checked directly against the existing browser primitives. */
class WriteHarnessTest {
    private val preferences = AppPreferences(ownerAthleteId = COACH, coachedAthleteIds = listOf(RUNNER))

    @Test
    fun tabsShareStorageAndAStaleTabCannotOverwrite() =
        runTest {
            withWriteHarness {
                seedPreferences(preferences)
                val a = tab("A")
                val b = tab("B")
                val seenByA = requireNotNull(a.store.load(COACH))
                val seenByB = requireNotNull(b.store.load(COACH))
                assertTrue(b.store.replace(seenByB, preferences.copy(display = DisplayPrefs(theme = "DARK"))))
                assertFalse(a.store.replace(seenByA, preferences.copy(display = DisplayPrefs(theme = "LIGHT"))))
                assertEquals("DARK", storedPreferences()?.display?.theme)
            }
        }

    @Test
    fun tabsShareWebLocksButNotInTabCoordinators() =
        runTest {
            withWriteHarness {
                val a = tab("A")
                val b = tab("B")
                a.guarded(RUNNER, "busy") {
                    assertEquals("busy", b.guarded(RUNNER, "busy") { "wrong" })
                    assertEquals(setOf(RUNNER), a.coordinator.inFlight.value)
                    assertTrue(
                        b.coordinator.inFlight.value
                            .isEmpty(),
                    )
                    "done"
                }
                assertEquals("free", b.guarded(RUNNER, "busy") { "free" })
            }
        }

    @Test
    fun persistenceFaultsFailClosedAndRestore() =
        runTest {
            withWriteHarness {
                seedPreferences(preferences)
                val tab = tab("A")
                val snapshot = requireNotNull(tab.store.load(COACH))
                withQuotaExceeded { assertFails { tab.store.replace(snapshot, preferences.copy(coachedAthleteIds = emptyList())) } }
                withStorageUnavailable { assertFails { tab.store.load(COACH) } }
                assertEquals(preferences, storedPreferences())
                corruptStoredRecord()
                assertFails { tab.store.load(COACH) }
            }
            withWriteHarness { assertNull(storedPreferences()) }
        }

    @Test
    fun missingWebLocksFailClosedAndRestore() =
        runTest {
            withWriteHarness {
                val tab = tab("A")
                var ran = false
                withoutWebLocks { assertFails { tab.guarded(RUNNER, Unit) { ran = true } } }
                assertFalse(ran)
                assertEquals("ok", tab.guarded(RUNNER, "busy") { "ok" })
            }
        }

    @Test
    fun otherBrowsingContextHoldsARealLock() =
        runTest {
            withWriteHarness {
                val held = holdInOtherBrowsingContext(BrowserWriteResources.ownerLibrary(COACH)) ?: return@withWriteHarness
                try {
                    assertEquals("busy", tab("A").guarded(RUNNER, "busy") { "wrong" })
                } finally {
                    held.release()
                }
                assertTrue(eventually { tab("A").guarded(RUNNER, false) { true } })
            }
        }
}
