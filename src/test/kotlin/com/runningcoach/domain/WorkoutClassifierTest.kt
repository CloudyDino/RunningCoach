package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WorkoutClassifierTest {
    private val method = DanielsMethod()
    private val bands = method.bands(VDOT)
    private val start = LocalDate.of(2027, 3, 1)
    private val folder = FolderSnapshot(FOLDER_ID, "Spring", start)

    private fun easy(miles: Double) =
        LeafStep(StepLabels.EASY, null, miles * METERS_PER_MILE, DistanceUnit.MI, bands.e, StepIntensity.ACTIVE)

    private fun workout(
        name: String,
        vararg steps: StepNode,
        day: Int = 0,
    ) = PlanWorkout(1, FOLDER_ID, day, name, null, WorkoutDoc(steps.toList()))

    private fun classifyOne(
        workout: PlanWorkout,
        raceDate: LocalDate? = null,
    ) = WorkoutClassifier.classify(folder, listOf(workout), method, bands, raceDate).workouts.single()

    @Test
    fun `a race is RACE before any QUALITY test, by label, name or goal race date (AC 9)`() {
        val generated = PlanFixtures.plan(PlanFixtures.request(method), 1.0)
        val race = readBack(generated).let { WorkoutClassifier.classify(it.first, it.second, method, generated.bands, null) }
        val threshold = LeafStep(null, null, 5000.0, DistanceUnit.KM, bands.t, StepIntensity.INTERVAL)

        assertEquals(WorkoutKind.RACE, race.workouts.last().kind)
        assertEquals(WorkoutKind.RACE, classifyOne(workout("RACE Spring 5K", threshold)).kind)
        assertEquals(WorkoutKind.RACE, classifyOne(workout("Spring 5K", threshold.copy(label = "Goal Race"))).kind)
        assertEquals(WorkoutKind.RACE, classifyOne(workout("5K", threshold, day = 5), raceDate = start.plusDays(5)).kind)
        assertEquals(WorkoutKind.QUALITY, classifyOne(workout("5K", threshold, day = 5), raceDate = start.plusDays(6)).kind)
    }

    @Test
    fun `stride and hill labels zone as STRIDE and HILL before nearest band, so R-paced strides are not QUALITY (AC 10)`() {
        val strides = LeafStep(StepLabels.STRIDES, 20, null, null, bands.r, StepIntensity.ACTIVE)
        val hill = LeafStep("Hill Sprints", 10, null, null, bands.r, StepIntensity.ACTIVE)
        val walk = LeafStep(StepLabels.WALK_BACK, 60, null, null, bands.rest, StepIntensity.REST)
        val withStrides = classifyOne(workout("Easy 4.0 mi + 6 Strides", easy(4.0), RepeatBlock(6, listOf(strides, walk))))
        val withHills = classifyOne(workout("Easy 4.0 mi + 6 Hill Sprints", easy(4.0), RepeatBlock(6, listOf(hill, walk))))

        assertEquals(Zone.STRIDE, WorkoutClassifier.leafZone(strides.copy(label = "Stride"), bands))
        assertEquals(Zone.HILL, WorkoutClassifier.leafZone(hill, bands))
        assertEquals(Zone.R, WorkoutClassifier.leafZone(strides.copy(label = StepLabels.R), bands))
        assertEquals(WorkoutKind.EASY, withStrides.kind)
        assertTrue(withStrides.hasStrides)
        assertEquals(WorkoutKind.EASY, withHills.kind)
        assertTrue(withHills.hasHillSprints)
    }

    @Test
    fun `long-run exceptions are taken earliest first and never in adjacent weeks (AC 21)`() {
        // Four consecutive weeks of 4+4+4 mi easy and a 7 mi long run: 37% each, above Daniels' share.
        val week = listOf(0 to easy(4.0), 1 to easy(4.0), 3 to easy(4.0), 6 to easy(7.0).copy(label = StepLabels.LONG))

        fun run(
            id: Long,
            day: Int,
            step: LeafStep,
        ) = PlanWorkout(id, FOLDER_ID, day, "Run", null, WorkoutDoc(listOf(step)))
        val weeks = (0 until 4).flatMap { w -> week.mapIndexed { i, (day, step) -> run(w * 10L + i, w * 7 + day, step) } }
        val plan = WorkoutClassifier.classify(folder, weeks, method, bands, null)

        assertEquals(listOf(0, 1, 2, 3), WorkoutClassifier.longRunShareViolations(plan))
        assertEquals(listOf(1, 3), WorkoutClassifier.flaggedLongRunWeeks(plan))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("generatedPlans")
    fun `classifier week volumes equal the generator's for generated plans (AC 11)`(
        name: String,
        plan: GeneratedPlan,
    ) {
        val (folder, workouts) = readBack(plan)

        val analysed = WorkoutClassifier.classify(folder, workouts, plan.spec.method, plan.bands, plan.spec.raceDate)

        val weeks = plan.workouts.maxOf { it.weekIndex } + 1
        assertEquals(weeks, analysed.weekCount)
        for (i in 0 until weeks) assertEquals(plan.weekVolume(i), analysed.weekVolume(i), 1e-6, "$name week $i")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("generatedPlans")
    fun `a generated plan read back unchanged passes AfterCreate verification (AC 12)`(
        name: String,
        plan: GeneratedPlan,
    ) {
        val (folder, workouts) = readBack(plan)
        val input =
            VerificationInput(
                folder = folder,
                workouts = workouts,
                expectedWorkoutCount = plan.workouts.size,
                method = plan.spec.method,
                bands = plan.bands,
                appliedPlan = null,
                requestedStartDate = plan.spec.startDate,
                raceDate = plan.spec.raceDate,
                futureEvents = null,
                today = PlanFixtures.TODAY,
                scope = VerificationScope.AfterCreate,
            )

        val report = PlanVerifier.verify(input)

        assertTrue(report.passed, "$name: ${report.failing}")
    }

    @Test
    fun `an unpaced step is converted at the easy band, not counted as zero volume`() {
        val unpaced = easy(4.0).copy(pace = null)
        val classified = classifyOne(workout("Easy", unpaced))
        val expectedSec = easy(4.0).volume(VolumeUnit.TIME_SEC)

        assertTrue(expectedSec > 0.0)
        assertEquals(expectedSec, classified.zoneTimeSec.getValue(Zone.E), 1e-6)
        assertEquals(4.0 * METERS_PER_MILE, classified.volume, 1e-6)
        val singles = SinglesMethod()
        val timed = WorkoutClassifier.classify(folder, listOf(workout("Easy", unpaced)), singles, bands, null).workouts.single()
        assertEquals(expectedSec, timed.volume, 1e-6)
    }

    @Test
    fun `a distance step without a unit is not fully encodable, as the encoder cannot write it`() {
        val unitless = easy(4.0).copy(distanceUnit = null)

        assertTrue(WorkoutClassifier.isFullyEncodable(WorkoutDoc(listOf(easy(4.0)))))
        assertTrue(!WorkoutClassifier.isFullyEncodable(WorkoutDoc(listOf(unitless))))
        assertTrue(WorkoutClassifier.isFullyEncodable(WorkoutDoc(listOf(unitless.copy(durationSec = 1800)))))
    }

    companion object {
        private const val VDOT = 50.0
        private const val FOLDER_ID = 77L

        /** [plan] as intervals.icu returns it: ids ascending in day order, steps parsed back unchanged. */
        fun readBack(plan: GeneratedPlan): Pair<FolderSnapshot, List<PlanWorkout>> =
            FolderSnapshot(FOLDER_ID, plan.spec.name, plan.spec.startDate) to
                plan.workouts.mapIndexed {
                    index,
                    w,
                    ->
                    PlanWorkout(index + 1L, FOLDER_ID, w.day, w.name, w.description, WorkoutDoc(w.steps))
                }

        @JvmStatic
        fun generatedPlans(): List<Arguments> =
            listOf(
                Arguments.of("Daniels", PlanFixtures.plan(PlanFixtures.request(DanielsMethod()), 1.0)),
                Arguments.of("Singles", PlanFixtures.plan(PlanFixtures.request(SinglesMethod()), 1.0)),
            )
    }
}
