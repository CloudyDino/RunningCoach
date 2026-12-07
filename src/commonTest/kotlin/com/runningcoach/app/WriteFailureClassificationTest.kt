package com.runningcoach.app

import com.runningcoach.data.IntervalsApiException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WriteFailureClassificationTest {
    @Test
    fun uncertainWritesIncludeTransportAndServerErrorsButNotClientRejections() {
        val cases =
            listOf(
                Triple(null, false, true),
                Triple(199, false, false),
                Triple(200, true, true),
                Triple(299, true, true),
                Triple(300, false, false),
                Triple(400, false, false),
                Triple(499, false, false),
                Triple(500, false, true),
                Triple(503, false, true),
            )
        for ((status, success, uncertain) in cases) {
            val error = IntervalsApiException("POST", "/synthetic", status, "synthetic failure")
            assertEquals(success, error.answeredSuccess, "status $status")
            assertEquals(uncertain, error.mayHaveLanded, "status $status")
        }
    }

    @Test
    fun explicitUncertaintyIsNotOverriddenByAClientErrorStatus() {
        val error = IntervalsApiException("POST", "/synthetic", 422, "synthetic failure", writeOutcomeUncertain = true)
        assertTrue(error.mayHaveLanded)
    }
}
