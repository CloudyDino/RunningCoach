package com.runningcoach.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class PortableLoadRunnerTest {
    @Test
    fun supersededLoadDoesNotClearNewerStatus() =
        runTest {
            val statuses = mutableListOf<Pair<Boolean, String?>>()
            val first = CompletableDeferred<Unit>()
            val second = CompletableDeferred<Unit>()
            val runner = PortableLoadRunner(this, { "failed" }) { loading, error -> statuses += loading to error }
            runner.launch { first.await() }
            runCurrent()
            runner.launch { second.await() }
            runCurrent()
            assertEquals(listOf<Pair<Boolean, String?>>(true to null, true to null), statuses)
            second.complete(Unit)
            runCurrent()
            assertEquals(listOf<Pair<Boolean, String?>>(true to null, true to null, false to null), statuses)
        }
}
