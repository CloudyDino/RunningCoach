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
 * excludes `BrowserOnly*` classes from the Node run, and each test fails rather than passing if no browser is present.
 */
class BrowserOnlyWritePathTest {
    @Test
    fun lockHeldByAnotherBrowsingContextBlocksTheWrite() =
        runHarnessTest { WritePathMatrix(ReferenceSwapWrite()).lockHeldByAnotherBrowsingContextBlocksTheWrite() }

    @Test
    fun matrixCatchesAPathThatOnlyLocksWithinTheTab() =
        runHarnessTest {
            assertFailsWith<AssertionError> {
                WritePathMatrix(ReferenceSwapWrite(Unsafe.IN_TAB_LOCK_ONLY)).lockHeldByAnotherBrowsingContextBlocksTheWrite()
            }
        }

    @Test
    fun otherBrowsingContextHoldsARealLock() =
        runHarnessTest {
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
