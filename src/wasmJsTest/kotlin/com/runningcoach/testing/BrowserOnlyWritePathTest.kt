package com.runningcoach.testing

import com.runningcoach.app.BrowserWriteResources
import com.runningcoach.testing.ReferenceSwapWrite.Unsafe
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Scenarios that need a second real document, so they run only in `wasmJsBrowserTest` (Chrome): build.gradle.kts
 * excludes `BrowserOnly*` classes from the Node run. Whatever runs them, each test first requires a browser and fails
 * with [IllegalStateException] without one, so none can pass vacuously.
 */
class BrowserOnlyWritePathTest {
    @Test
    fun thresholdChangeRespectsAnotherDocumentsLock() =
        runHarnessTest {
            requireBrowser()
            WritePathMatrix(ThresholdWritePath()).lockHeldByAnotherBrowsingContextBlocksTheWrite()
        }

    @Test
    fun availabilityChangesRespectAnotherDocumentsLock() =
        runHarnessTest {
            requireBrowser()
            for (delete in listOf(false, true)) {
                WritePathMatrix(AvailabilityChangePath(delete)).lockHeldByAnotherBrowsingContextBlocksTheWrite()
            }
        }

    @Test
    fun movesAndDeletionsRespectAnotherDocumentsLock() =
        runHarnessTest {
            requireBrowser()
            for (swap in listOf(false, true)) WritePathMatrix(MoveWritePath(swap)).lockHeldByAnotherBrowsingContextBlocksTheWrite()
            WritePathMatrix(WorkoutDeleteWritePath()).lockHeldByAnotherBrowsingContextBlocksTheWrite()
        }

    @Test
    fun acceptsRespectAnotherDocumentsLock() =
        runHarnessTest {
            requireBrowser()
            WritePathMatrix(AcceptWritePath()).lockHeldByAnotherBrowsingContextBlocksTheWrite()
        }

    @Test
    fun lockHeldByAnotherBrowsingContextBlocksTheWrite() =
        runHarnessTest {
            requireBrowser()
            WritePathMatrix(ReferenceSwapWrite()).lockHeldByAnotherBrowsingContextBlocksTheWrite()
        }

    @Test
    fun matrixCatchesAPathThatOnlyLocksWithinTheTab() =
        runHarnessTest {
            requireBrowser()
            assertFailsWith<AssertionError> {
                WritePathMatrix(ReferenceSwapWrite(Unsafe.IN_TAB_LOCK_ONLY)).lockHeldByAnotherBrowsingContextBlocksTheWrite()
            }
        }

    @Test
    fun otherBrowsingContextHoldsARealLock() =
        runHarnessTest {
            requireBrowser()
            withWriteHarness {
                val held =
                    holdInOtherBrowsingContext(BrowserWriteResources.ownerLibrary(COACH))
                        ?: fail("No real browser: run this class only in wasmJsBrowserTest")
                try {
                    assertEquals("busy", tab("A").guarded(RUNNER, "busy") { "wrong" })
                } finally {
                    held.release()
                }
                assertTrue(eventually { tab("A").guarded(RUNNER, false) { true } })
            }
        }
}

private fun requireBrowser() = check(hasDocument()) { "No real browser: run BrowserOnly tests only in wasmJsBrowserTest" }

private fun hasDocument(): Boolean = js("typeof document !== 'undefined'")
