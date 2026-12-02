package com.runningcoach.domain

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class WorkoutTextEditorTest {
    private val easy = PaceBand(560.0, 580.0)
    private val long = PaceBand(540.0, 570.0)
    private val sprint = PaceBand(360.0, 390.0)
    private val walk = PaceBand(720.0, 840.0)

    // Read back as intervals.icu returns it: every paced step has a distance AND a duration, and no unit.
    private fun readBack(
        label: String?,
        seconds: Int,
        pace: PaceBand,
        intensity: StepIntensity,
    ) = LeafStep(label, seconds, seconds / pace.midSecPerMi * METERS_PER_MILE, null, pace, intensity)

    private fun miles(
        label: String?,
        mi: Double,
        pace: PaceBand,
        intensity: StepIntensity,
    ) = readBack(label, (mi * pace.midSecPerMi).toInt(), pace, intensity).copy(distanceM = mi * METERS_PER_MILE)

    private val hillDescription =
        """
        Easy miles with hill sprints

        - 3mi 9:20-9:40/mi Easy

        6x
        - hill sprints 10s 6:00/mi-6:30/mi Pace intensity=interval
        - walk back 90s 12:00/mi-14:00/mi Pace intensity=rest

        - 1mi 9:20-9:40/mi Easy
        """.trimIndent()

    private val hillDoc =
        listOf(
            miles(null, 3.0, easy, StepIntensity.ACTIVE),
            RepeatBlock(
                6,
                listOf(
                    readBack(StepLabels.HILL_SPRINTS, 10, sprint, StepIntensity.INTERVAL),
                    readBack(StepLabels.WALK_BACK, 90, walk, StepIntensity.REST),
                ),
            ),
            miles(null, 1.0, easy, StepIntensity.ACTIVE),
        )

    private val longDescription =
        """
        - warm up 1mi 9:20/mi-9:40/mi Pace intensity=warmup
        - long 10mi 9:00/mi-9:30/mi Pace intensity=active
        - cool down 1mi 9:20/mi-9:40/mi Pace intensity=cooldown
        """.trimIndent()

    private val longDoc =
        listOf(
            miles(StepLabels.WARM_UP, 1.0, easy, StepIntensity.WARMUP),
            miles(StepLabels.LONG, 10.0, long, StepIntensity.ACTIVE),
            miles(StepLabels.COOL_DOWN, 1.0, easy, StepIntensity.COOLDOWN),
        )

    @Test
    fun `the read-back fixture is the trap - encoding it turns miles into seconds`() {
        assertFalse("3mi" in WorkoutEncoder.encode(hillDoc))
    }

    @Test
    fun `removing hill sprints keeps every other line byte-identical and distance steps as distance`() {
        val edited = WorkoutTextEditor.edit(hillDescription, hillDoc, hillDoc.filterIsInstance<LeafStep>())

        assertEquals(
            """
            Easy miles with hill sprints

            - 3mi 9:20-9:40/mi Easy

            - 1mi 9:20-9:40/mi Easy
            """.trimIndent(),
            edited,
        )
    }

    @Test
    fun `trimming the long run re-encodes only that line, in miles`() {
        val trimmed = longDoc[1] as LeafStep
        val after = listOf(longDoc[0], trimmed.copy(distanceM = 8 * METERS_PER_MILE, durationSec = 8 * 555), longDoc[2])

        val edited = WorkoutTextEditor.edit(longDescription, longDoc, after)

        assertEquals(
            """
            - warm up 1mi 9:20/mi-9:40/mi Pace intensity=warmup
            - long 8mi 9:00/mi-9:30/mi Pace intensity=active
            - cool down 1mi 9:20/mi-9:40/mi Pace intensity=cooldown
            """.trimIndent(),
            edited,
        )
    }

    @Test
    fun `a distance-only replacement of a timed step is written as time at its pace, or refused without a pace`() {
        val description = "- easy 40m 9:20/mi-9:40/mi Pace intensity=active"
        val read = readBack(StepLabels.EASY, 2400, easy, StepIntensity.ACTIVE)
        val threeMiles = LeafStep(StepLabels.EASY, null, 3 * METERS_PER_MILE, DistanceUnit.MI, easy, StepIntensity.ACTIVE)
        val seconds = (3 * easy.midSecPerMi).toInt()

        val edited = WorkoutTextEditor.edit(description, listOf(read), listOf(threeMiles))

        val timed = threeMiles.copy(durationSec = seconds, distanceM = null, distanceUnit = null)
        assertEquals("- easy ${WorkoutEncoder.amount(timed)} 9:20/mi-9:40/mi Pace intensity=active", edited)
        assertNull(WorkoutTextEditor.edit(description, listOf(read), listOf(threeMiles.copy(pace = null))))
    }

    @Test
    fun `a bulleted note without an amount is kept as a note, not taken for a step`() {
        val withNote = "- Bring water\n$longDescription"
        val trimmed = longDoc[1] as LeafStep
        val after = listOf(longDoc[0], trimmed.copy(distanceM = 8 * METERS_PER_MILE, durationSec = 8 * 555), longDoc[2])

        val edited = WorkoutTextEditor.edit(withNote, longDoc, after)

        assertEquals(
            """
            - Bring water
            - warm up 1mi 9:20/mi-9:40/mi Pace intensity=warmup
            - long 8mi 9:00/mi-9:30/mi Pace intensity=active
            - cool down 1mi 9:20/mi-9:40/mi Pace intensity=cooldown
            """.trimIndent(),
            edited,
        )
    }

    @Test
    fun `a step inserted beside a timed step is written as time, as the injury cut splits a timed long run`() {
        val description = "- long 90m 9:00/mi-9:30/mi Pace intensity=active"
        // intervals.icu reads it back with a distance too, whose unit the app infers.
        val read = readBack(StepLabels.LONG, 5400, long, StepIntensity.ACTIVE).copy(distanceUnit = DistanceUnit.MI)
        val half = checkNotNull(read.distanceM) / 2
        val rest = read.copy(durationSec = 2700, distanceM = half)
        val marker = rest.copy(label = "injury cut march first")

        val edited = WorkoutTextEditor.edit(description, listOf(read), listOf(rest, marker))

        assertEquals(
            """
            - long 45m 9:00/mi-9:30/mi Pace intensity=active

            - injury cut march first 45m 9:00/mi-9:30/mi Pace intensity=active
            """.trimIndent(),
            edited,
        )
    }

    @Test
    fun `a re-paced step keeps its original amount text and a repeat count change keeps its step lines`() {
        val block = hillDoc[1] as RepeatBlock
        val after = listOf(hillDoc[0], block.copy(reps = 4), (hillDoc[2] as LeafStep).copy(pace = long))

        val edited = WorkoutTextEditor.edit(hillDescription, hillDoc, after)

        assertEquals(
            hillDescription
                .replace("6x", "4x")
                .replace("- 1mi 9:20-9:40/mi Easy", "- 1mi 9:00/mi-9:30/mi Pace intensity=active"),
            edited,
        )
    }

    @Test
    fun `a single-step edit of an external description keeps blank lines, notes and trailing whitespace byte-identical`() {
        val lines =
            listOf(
                "Long Run 10.0 mi  ",
                "",
                "Notes:\tkeep it conversational ",
                "- Bring water",
                "",
                "",
                "- warm up 1mi 9:20/mi-9:40/mi Pace intensity=warmup",
                "- long 10mi 9:00/mi-9:30/mi Pace intensity=active",
                "- cool down 1mi 9:20/mi-9:40/mi Pace intensity=cooldown",
                "",
            )
        val trimmed = longDoc[1] as LeafStep
        val after = listOf(longDoc[0], trimmed.copy(distanceM = 8 * METERS_PER_MILE, durationSec = 8 * 555), longDoc[2])

        val edited = WorkoutTextEditor.edit(lines.joinToString("\n"), longDoc, after)

        val expected = lines.map { if (it.startsWith("- long ")) "- long 8mi 9:00/mi-9:30/mi Pace intensity=active" else it }
        assertEquals(expected.joinToString("\n"), edited)
    }

    @Test
    fun `a description whose step lines do not match the doc is refused`() {
        assertNull(WorkoutTextEditor.edit("- 3mi 9:20-9:40/mi Easy", hillDoc, hillDoc.take(1)))
    }
}
