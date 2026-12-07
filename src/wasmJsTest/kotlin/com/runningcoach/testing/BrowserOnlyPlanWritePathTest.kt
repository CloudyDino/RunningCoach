package com.runningcoach.testing

import kotlin.test.Test

/** The plan write's cross-document lock scenario; like every `BrowserOnly*` class it runs only in Chrome. */
class BrowserOnlyPlanWritePathTest {
    @Test
    fun planWritesRespectAnotherDocumentsLock() =
        runHarnessTest {
            check(hasDocument()) { "No real browser: run BrowserOnly tests only in wasmJsBrowserTest" }
            WritePathMatrix(PlanReplacePath()).lockHeldByAnotherBrowsingContextBlocksTheWrite()
            WritePathMatrix(AwayRevisionPath()).lockHeldByAnotherBrowsingContextBlocksTheWrite()
        }
}

private fun hasDocument(): Boolean = js("typeof document !== 'undefined'")
