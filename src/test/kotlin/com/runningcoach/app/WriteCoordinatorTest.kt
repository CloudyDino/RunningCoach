package com.runningcoach.app

import kotlinx.coroutines.test.runTest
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

    private companion object {
        /** What runOrBusy returns for a write it did not run; no block here returns it. */
        const val BUSY = -1
    }
}
