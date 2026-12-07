package com.runningcoach.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WriteCoordinatorTest {
    @Test
    fun `a closed coordinator refuses writes until reopened, and every finished write is counted`() =
        runTest {
            val writes = WriteCoordinator()

            assertEquals(1, writes.runOrBusy("i1", BUSY) { 1 })
            assertEquals(1L, writes.finishedWrites.value)
            assertTrue(writes.close())
            assertEquals(BUSY, writes.runOrBusy("i1", BUSY) { 2 })
            assertEquals(1L, writes.finishedWrites.value)

            writes.reopen()
            assertEquals(3, writes.runOrBusy("i1", BUSY) { 3 })
            assertEquals(2L, writes.finishedWrites.value)
        }

    @Test
    fun `it cannot be closed while a write is in flight`() =
        runTest {
            val writes = WriteCoordinator()

            writes.runOrBusy("i1", Unit) {
                assertFalse(writes.close())
                assertEquals(setOf("i1"), writes.inFlight.value)
            }

            assertTrue(writes.close())
        }

    @Test
    fun `simultaneous desktop threads acquire only one athlete slot`() =
        runBlocking {
            withTimeout(10_000) {
                val writes = WriteCoordinator()
                val start = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val rejected = Channel<Unit>(Channel.UNLIMITED)
                val attempts =
                    (1..16).map {
                        async(Dispatchers.Default) {
                            start.await()
                            val result =
                                writes.runOrBusy("i1", false) {
                                    release.await()
                                    true
                                }
                            if (!result) rejected.send(Unit)
                            result
                        }
                    }
                start.complete(Unit)
                repeat(15) { rejected.receive() }
                assertEquals(setOf("i1"), writes.inFlight.value)
                assertFalse(writes.close())
                release.complete(Unit)
                assertEquals(1, attempts.awaitAll().count { it })
                assertEquals(1L, writes.finishedWrites.value)
            }
        }

    private companion object {
        /** What runOrBusy returns for a write it did not run; no block here returns it. */
        const val BUSY = -1
    }
}
