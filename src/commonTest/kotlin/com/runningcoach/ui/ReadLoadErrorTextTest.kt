package com.runningcoach.ui

import com.runningcoach.data.IntervalsApiException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class ReadLoadErrorTextTest {
    @Test
    fun coachedAthlete403IsDistinguishedFromOwner403() {
        fun error(path: String) = IntervalsApiException("GET", path, 403, "private response body")
        val coached = readLoadErrorText(error("/athlete/i900002/events"), true, listOf("i900002")) { "Synthetic Runner" }
        assertContains(coached, "Synthetic Runner hasn't allowed apps")
        assertContains(coached, "Settings → Apps")
        val owner = readLoadErrorText(error("/athlete/i900001/events"), true, listOf("i900002")) { "Synthetic Runner" }
        assertEquals(
            "intervals.icu refused this request (HTTP 403). Check your sign-in permissions in intervals.icu Settings → Apps.",
            owner,
        )
    }
}
