package com.runningcoach.testing

import com.runningcoach.app.BrowserWriteResources
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** The plan writes' cross-document lock scenarios; like every `BrowserOnly*` class they run only in Chrome. */
class BrowserOnlyPlanWritePathTest {
    @Test
    fun planReplaceRespectsAnotherDocumentsLock() =
        runHarnessTest {
            requireBrowser()
            WritePathMatrix(PlanReplacePath()).lockHeldByAnotherBrowsingContextBlocksTheWrite()
        }

    /**
     * As on desktop, [com.runningcoach.app.RevisionService] reads the folders and the athlete's today to build the
     * revision before it takes the lock, so only its writes, not its reads, wait for the lock.
     */
    @Test
    fun awayRevisionRespectsAnotherDocumentsLock() =
        runHarnessTest {
            requireBrowser()
            val path = AwayRevisionPath()
            withWriteHarness(path.upstream()) {
                path.seed(this)
                val tab = tab("A")
                val reviewed = path.review(tab)
                val held =
                    holdInOtherBrowsingContext(BrowserWriteResources.athlete(RUNNER))
                        ?: fail("This scenario needs a real browser; run it only in wasmJsBrowserTest")
                try {
                    assertEquals(WriteOutcome.BUSY, path.write(tab, reviewed))
                    assertTrue(upstream.writes().isEmpty(), "A blocked write reached intervals.icu: ${upstream.writes()}")
                } finally {
                    held.release()
                }
                var outcome = WriteOutcome.BUSY
                eventually {
                    outcome = path.write(tab, path.review(tab))
                    outcome != WriteOutcome.BUSY
                }
                assertEquals(WriteOutcome.SUCCEEDED, outcome)
                path.verifySucceeded(this, reviewed)
            }
        }
}

private fun requireBrowser() = check(hasDocument()) { "No real browser: run BrowserOnly tests only in wasmJsBrowserTest" }

private fun hasDocument(): Boolean = js("typeof document !== 'undefined'")
