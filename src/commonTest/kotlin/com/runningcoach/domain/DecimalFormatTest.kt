package com.runningcoach.domain

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DecimalFormatTest {
    @Test
    fun roundsShortestDecimalsAndPreservesDesktopZeroFormatting() {
        val cases =
            listOf(
                Triple(1.005, "1.01", "1.0"),
                Triple(-1.005, "-1.01", "-1.0"),
                Triple(9.95, "9.95", "10.0"),
                Triple(-0.001, "0", "-0.0"),
                Triple(-0.0, "0", "-0.0"),
                Triple(1e-7, "0", "0.0"),
                Triple(1e23, "100000000000000000000000", "100000000000000000000000.0"),
                Triple(999999999999999872.0, "999999999999999900", "999999999999999900.0"),
            )
        for ((value, decimal, oneDecimal) in cases) {
            assertEquals(decimal, formatDecimal(value), "$value")
            assertEquals(oneDecimal, formatOneDecimal(value), "$value")
        }
        assertEquals("NaN", formatOneDecimal(Double.NaN))
        assertEquals("Infinity", formatOneDecimal(Double.POSITIVE_INFINITY))
        assertEquals("-Infinity", formatOneDecimal(Double.NEGATIVE_INFINITY))
        assertFailsWith<IllegalArgumentException> { formatDecimal(Double.POSITIVE_INFINITY) }
    }

    @Test
    fun distanceTitlesUseTheChosenUnit() {
        assertEquals("1.0", distanceFigure(METERS_PER_MILE, DistanceUnit.MI))
        assertEquals("1", distanceFigure(1000.0, DistanceUnit.KM))
        assertEquals("1.3", distanceFigure(1250.0, DistanceUnit.KM))
        assertEquals("30224258245994150", distanceFigure(Double.fromBits(4898288164622697072), DistanceUnit.KM))
    }

    @Test
    fun syntheticDecimalCorpusMatchesDesktop() {
        val random = Random(4893)
        var hash = 1
        repeat(10_000) {
            val value = Double.fromBits(random.nextLong())
            if (value.isFinite()) {
                hash = 31 * hash + formatDecimal(value).hashCode()
                hash = 31 * hash + formatOneDecimal(value).hashCode()
                hash = 31 * hash + distanceFigure(value, DistanceUnit.KM).hashCode()
                hash = 31 * hash + distanceFigure(value, DistanceUnit.MI).hashCode()
            }
        }
        assertEquals(457043880, hash)
    }

    @Test
    fun directedRoundingMatchesDesktopOnEdgesAndSyntheticCorpus() {
        assertEquals("35.4", ceilingOneDecimal(35.31))
        assertEquals("35.3", ceilingOneDecimal(35.3))
        assertEquals("-35.3", ceilingOneDecimal(-35.31))
        assertEquals("0", ceilingOneDecimal(-0.001))
        assertEquals(-2.0, roundIntegralDecimal(-1.5, DecimalRounding.HALF_UP))
        assertEquals(-2.0, roundIntegralDecimal(-1.1, DecimalRounding.FLOOR))
        assertEquals(2.0, roundIntegralDecimal(1.1, DecimalRounding.CEILING))
        assertFailsWith<IllegalArgumentException> { ceilingOneDecimal(Double.NaN) }

        val random = Random(9348)
        var hash = 1
        repeat(10_000) {
            val value = Double.fromBits(random.nextLong())
            if (value.isFinite()) {
                hash = 31 * hash + ceilingOneDecimal(value).hashCode()
                for (mode in DecimalRounding.entries) {
                    hash = 31 * hash + roundIntegralDecimal(value, mode).toBits().hashCode()
                }
            }
        }
        assertEquals(103056731, hash)
    }
}
