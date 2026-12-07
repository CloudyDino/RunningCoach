package com.runningcoach.ui

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class SharedReplaceWriteTest {
    @Test
    fun reportsSerializationFailureButDoesNotHideUnexpectedErrorsOrCancellation() {
        var reported: Exception? = null
        val result: String? = stoppable({ reported = it }) { throw SerializationException("invalid") }
        assertNull(result)
        assertEquals("invalid", reported?.message)
        assertFailsWith<IllegalStateException> {
            stoppable({ reported = it }) { error("unexpected") }
        }
        assertFailsWith<CancellationException> {
            stoppable({ reported = it }) { throw CancellationException("cancelled") }
        }
        assertEquals("invalid", reported?.message)
    }
}
