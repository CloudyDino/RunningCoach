package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals

class SuggestionDiffPortableTest {
    @Test
    fun `preview highlights the changed amount but hides encoder noise`() {
        assertEquals(
            listOf(
                DiffLine("- easy 4mi", Change.REMOVED, listOf(7..7)),
                DiffLine("- easy 3mi", Change.ADDED, listOf(7..7)),
                DiffLine("- walk", Change.SAME),
            ),
            diffLines("- easy 4mi intensity=active\n- walk $INCOMPLETE_STEP", "- easy 3mi\n- walk"),
        )
    }

    @Test
    fun `unpaired lines highlight their full content`() {
        assertEquals(
            listOf(
                DiffLine("x", Change.SAME),
                DiffLine("6x", Change.REMOVED, listOf(0..1)),
                DiffLine("- strides", Change.REMOVED, listOf(0..8)),
            ),
            diffLines("x\n6x\n- strides", "x"),
        )
    }
}
