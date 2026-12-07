package com.runningcoach.app

import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutEncoder
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EncodedStepsCommonTest {
    @Test
    fun repeatedStepsMustReadBackExactly() {
        val text =
            """
            4x
            - I 3m 6:30/mi-6:45/mi Pace intensity=interval
            - walk 90s 18:00/mi-24:00/mi Pace intensity=rest
            """.trimIndent()
        val doc = assertNotNull(DtoMapping.doc(EncodedSteps.parse(text)))
        assertTrue(EncodedSteps.reproduces(doc, WorkoutEncoder.encode(doc.steps)))
        assertFalse(EncodedSteps.reproduces(doc, text.replace("4x", "5x")))
        assertFalse(EncodedSteps.reproduces(doc, text.replace("walk", "jog")))
    }

    @Test
    fun roundedDistanceMustNotBeAcceptedAsExact() {
        val doc = WorkoutDoc(listOf(LeafStep("easy", null, 5005.0, DistanceUnit.KM, PaceBand(540.0, 600.0), StepIntensity.ACTIVE)))
        assertFalse(EncodedSteps.reproduces(doc, WorkoutEncoder.encode(doc.steps)))
    }
}
