package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals

class SafeBuildWarningTest {
    @Test
    fun `message includes the built peak, injury and missing recent run`() {
        val warning = SafeBuildWarning(50.0, 20.0, 11, 40.0, true, 6.0, null, builtPeak = 35.0)
        assertEquals(
            "Reaching 50.0 mi from 20.0 mi in 11 weeks exceeds the safe build rate; " +
                "the plan will peak at 35.0 mi. A recent injury rules out a faster regain of your past volume." +
                " Your longest week-1 run is 6.0 mi; you have no recent run.",
            warning.message { "$it mi" },
        )
    }

    @Test
    fun `message falls back to safe peak and includes recent run`() {
        val warning = SafeBuildWarning(50.0, 20.0, 11, 40.0, false, 6.0, 5.0)
        assertEquals(
            "Reaching 50.0 mi from 20.0 mi in 11 weeks exceeds the safe build rate; " +
                "the plan will peak at 40.0 mi. Your longest week-1 run is 6.0 mi; your longest recent run is 5.0 mi.",
            warning.message { "$it mi" },
        )
    }
}
