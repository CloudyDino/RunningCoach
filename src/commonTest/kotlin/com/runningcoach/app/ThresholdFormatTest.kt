package com.runningcoach.app

import com.runningcoach.domain.formatThreeDecimal
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class ThresholdFormatTest {
    @Test
    fun thresholdFormattingMatchesDesktop() {
        val examples =
            listOf(
                4.0 to "4.000",
                4.02336 to "4.023",
                1.2345 to "1.235",
                -0.0 to "-0.000",
                Double.NaN to "NaN",
                Double.POSITIVE_INFINITY to "Infinity",
                Double.NEGATIVE_INFINITY to "-Infinity",
            )
        examples.forEach { (value, expected) -> assertEquals(expected, formatThreeDecimal(value)) }
    }

    @Test
    fun thresholdFormattingMatchesDesktopAcrossSyntheticValues() {
        val random = Random(5349)
        var hash = 1
        repeat(10_000) {
            val value = Double.fromBits(random.nextLong())
            if (value.isFinite()) hash = 31 * hash + formatThreeDecimal(value).hashCode()
        }
        assertEquals(252268005, hash)
    }
}
