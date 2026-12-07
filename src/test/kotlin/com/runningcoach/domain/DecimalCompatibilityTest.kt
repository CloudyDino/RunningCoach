package com.runningcoach.domain

import org.junit.jupiter.api.Test
import kotlin.random.Random
import kotlin.test.assertEquals

class DecimalCompatibilityTest {
    @Test
    fun portableRoundingMatchesDesktopAcrossSyntheticDoubles() {
        val random = Random(4893)
        repeat(10_000) {
            val value = Double.fromBits(random.nextLong())
            if (value.isFinite()) {
                assertEquals(formatDecimal(value), roundedDecimal(value, 2, fixed = false, preserveNegativeZero = false), "$value")
                assertEquals(formatOneDecimal(value), roundedDecimal(value, 1, fixed = true, preserveNegativeZero = true), "$value")
            }
        }
    }
}
