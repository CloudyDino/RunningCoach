package com.runningcoach.app

import kotlin.test.Test
import kotlin.test.assertEquals

class ReplaceTokenTest {
    @Test
    fun `confirmed event IDs remain unchanged when source or returned set is mutated`() {
        val source = mutableSetOf(1L, 2L)
        val token = ReplaceToken(7, source)
        source.add(3L)
        (token.eventIds as? MutableSet<Long>)?.add(4L)
        assertEquals(setOf(1L, 2L), token.eventIds)
    }
}
