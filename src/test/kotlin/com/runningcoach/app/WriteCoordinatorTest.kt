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

            assertEquals(Exclusive.Ran(1), writes.runExclusive("i1") { 1 })
            assertEquals(1L, writes.finishedWrites.value)
            assertTrue(writes.close())
            assertEquals(Exclusive.Busy, writes.runExclusive("i1") { 2 })
            assertEquals(1L, writes.finishedWrites.value)

            writes.reopen()
            assertEquals(Exclusive.Ran(3), writes.runExclusive("i1") { 3 })
            assertEquals(2L, writes.finishedWrites.value)
        }

    @Test
    fun `it cannot be closed while a write is in flight`() =
        runTest {
            val writes = WriteCoordinator()

            writes.runExclusive("i1") {
                assertFalse(writes.close())
                assertEquals(setOf("i1"), writes.inFlight.value)
            }

            assertTrue(writes.close())
        }
}
