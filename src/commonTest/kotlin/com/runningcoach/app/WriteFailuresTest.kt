package com.runningcoach.app

import com.runningcoach.data.IntervalsApiException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WriteFailuresTest {
    @Test
    fun `failure receipts distinguish prior writes, success responses and uncertain writes`() {
        val previous = WrittenObject(WrittenObject.FOLDER, "1")
        val target = WrittenObject(WrittenObject.WORKOUT, "2")

        fun failure(status: Int?) =
            writeFailure("PUT workout", listOf(previous), target, IntervalsApiException("PUT", "/workout/2", status, "error"))

        assertEquals(listOf(previous, target), failure(200).written)
        assertTrue(failure(200).uncertain.isEmpty())
        assertEquals(listOf(previous), failure(null).written)
        assertEquals(listOf(target), failure(null).uncertain)
        assertEquals(listOf(target), failure(500).uncertain)
        assertTrue(failure(400).uncertain.isEmpty())
        assertEquals(listOf(previous), failure(400).written)
    }
}
