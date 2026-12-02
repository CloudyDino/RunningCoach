package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorkoutClassifierTest {
    private val method = DanielsMethod()
    private val bands = method.bands(VDOT)
    private val start = LocalDate.of(2027, 3, 1)
    private val folder = FolderSnapshot(FOLDER_ID, "Spring", start)

    private fun easy(miles: Double) =
        LeafStep(StepLabels.EASY, null, miles * METERS_PER_MILE, DistanceUnit.MI, bands.e, StepIntensity.ACTIVE)

    private fun tRep(pace: PaceBand?) = LeafStep(StepLabels.T, null, METERS_PER_MILE, DistanceUnit.MI, pace, StepIntensity.INTERVAL)

    private fun jog() = LeafStep(StepLabels.JOG, 60, null, null, bands.rest, StepIntensity.REST)

    private fun workout(
        name: String,
        vararg steps: StepNode,
        day: Int = 0,
    ) = PlanWorkout(1, FOLDER_ID, day, name, null, WorkoutDoc(steps.toList()))

    private fun classifyOne(
        workout: PlanWorkout,
        raceDate: LocalDate? = null,
    ) = WorkoutClassifier.classify(folder, listOf(workout), method, raceDate).workouts.single()

    @Test
    fun `a race is RACE before any QUALITY test, by label, name or goal race date (AC 9)`() {
        val generated = PlanFixtures.plan(PlanFixtures.request(method), 1.0)
        val race = readBack(generated).let { WorkoutClassifier.classify(it.first, it.second, method, null) }
        val threshold = LeafStep(StepLabels.T, null, 5000.0, DistanceUnit.KM, bands.t, StepIntensity.INTERVAL)

        assertEquals(WorkoutKind.RACE, race.workouts.last().kind)
        assertEquals(WorkoutKind.RACE, classifyOne(workout("RACE Spring 5K", threshold)).kind)
        assertEquals(WorkoutKind.RACE, classifyOne(workout("Spring 5K", threshold.copy(label = "Goal Race"))).kind)
        assertEquals(WorkoutKind.RACE, classifyOne(workout("5K", threshold, day = 5), raceDate = start.plusDays(5)).kind)
        assertEquals(WorkoutKind.QUALITY, classifyOne(workout("5K", threshold, day = 5), raceDate = start.plusDays(6)).kind)
    }

    @Test
    fun `stride and hill labels zone as STRIDE and HILL before zone labels, so R-paced strides are not QUALITY (AC 10)`() {
        val strides = LeafStep(StepLabels.STRIDES, 20, null, null, bands.r, StepIntensity.ACTIVE)
        val hill = LeafStep("Hill Sprints", 10, null, null, bands.r, StepIntensity.ACTIVE)
        val walk = LeafStep(StepLabels.WALK_BACK, 60, null, null, bands.rest, StepIntensity.REST)
        val withStrides = classifyOne(workout("Easy 4.0 mi + 6 Strides", easy(4.0), RepeatBlock(6, listOf(strides, walk))))
        val withHills = classifyOne(workout("Easy 4.0 mi + 6 Hill Sprints", easy(4.0), RepeatBlock(6, listOf(hill, walk))))

        assertEquals(Zone.STRIDE, WorkoutClassifier.leafZone(strides.copy(label = "Stride")))
        assertEquals(Zone.HILL, WorkoutClassifier.leafZone(hill))
        assertEquals(Zone.R, WorkoutClassifier.leafZone(strides.copy(label = StepLabels.R)))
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
        val plan = WorkoutClassifier.classify(folder, weeks, method, null)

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

        val analysed = WorkoutClassifier.classify(folder, workouts, plan.spec.method, plan.spec.raceDate)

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
    fun `an unpaced step is converted at the plan's labelled easy pace, not counted as zero volume`() {
        val workouts = listOf(workout("Easy", easy(4.0).copy(pace = null)), workout("Easy", easy(3.0), day = 1))
        val classified = WorkoutClassifier.classify(folder, workouts, method, null).workouts.first()
        val expectedSec = easy(4.0).volume(VolumeUnit.TIME_SEC)

        assertTrue(expectedSec > 0.0)
        assertEquals(expectedSec, classified.zoneTimeSec.getValue(Zone.E), 1e-6)
        assertEquals(4.0 * METERS_PER_MILE, classified.volume, 1e-6)
        val timed = WorkoutClassifier.classify(folder, workouts, SinglesMethod(), null).workouts.first()
        assertEquals(expectedSec, timed.volume, 1e-6)
    }

    @Test
    fun `a fully labelled plan with a hand-repaced workout still classifies by label and keeps its own paces`() {
        val session = listOf(easy(1.0), RepeatBlock(4, listOf(tRep(bands.t), jog())), easy(1.0))
        val repaced = listOf(easy(1.0), RepeatBlock(3, listOf(tRep(bands.e), jog())), easy(1.0))
        val workouts = listOf(workout("T", *session.toTypedArray()), workout("T", *repaced.toTypedArray(), day = 2).copy(id = 2))

        val plan = WorkoutClassifier.classify(folder, workouts, method, null)

        assertTrue(WorkoutClassifier.isFullyLabelled(workouts))
        assertEquals(listOf(WorkoutKind.QUALITY, WorkoutKind.QUALITY), plan.workouts.map { it.kind })
        assertEquals(3 * METERS_PER_MILE, plan.workouts[1].zoneDistanceM.getValue(Zone.T), 1e-6)
        assertEquals(bands.t, plan.paces[Zone.T])
        assertEquals(bands.e, plan.paces[Zone.E])
    }

    @Test
    fun `removing a paced step's zone label makes the plan external and the step reads as easy`() {
        val labelled = listOf(workout("T", easy(1.0), RepeatBlock(4, listOf(tRep(bands.t), jog()))))
        val unlabelled = listOf(workout("T", easy(1.0), RepeatBlock(4, listOf(tRep(bands.t).copy(label = null), jog()))))
        val renamed = listOf(workout("T", easy(1.0), RepeatBlock(4, listOf(tRep(bands.t).copy(label = "Tempo"), jog()))))

        assertTrue(WorkoutClassifier.isFullyLabelled(labelled))
        assertFalse(WorkoutClassifier.isFullyLabelled(unlabelled))
        assertFalse(WorkoutClassifier.isFullyLabelled(renamed))
        assertEquals(
            WorkoutKind.EASY,
            WorkoutClassifier
                .classify(folder, unlabelled, method, null)
                .workouts
                .single()
                .kind,
        )
    }

    @Test
    fun `a workout with no readable steps leaves the plan's zones and volume unknown, so it is not fully labelled`() {
        val labelled = workout("Easy", easy(4.0))

        assertTrue(WorkoutClassifier.isFullyLabelled(listOf(labelled)))
        assertFalse(WorkoutClassifier.isFullyLabelled(listOf(labelled, labelled.copy(id = 2, doc = null))))
        assertFalse(WorkoutClassifier.isFullyLabelled(listOf(labelled, labelled.copy(id = 2, doc = WorkoutDoc(emptyList())))))
    }

    @Test
    fun `an unpaced step needs a zone label too, or the plan is not fully labelled`() {
        val unpacedEasy = easy(4.0).copy(pace = null)
        val unpacedDrill = unpacedEasy.copy(label = "drills")

        assertTrue(WorkoutClassifier.isFullyLabelled(listOf(workout("Easy", unpacedEasy))))
        assertFalse(WorkoutClassifier.isFullyLabelled(listOf(workout("Easy", unpacedEasy, unpacedDrill))))
        assertFalse(WorkoutClassifier.isFullyLabelled(listOf(workout("Easy", unpacedEasy.copy(label = null)))))
        // A labelled step with no amount hides its volume just as surely.
        assertFalse(WorkoutClassifier.isFullyLabelled(listOf(workout("Easy", easy(4.0).copy(distanceM = null, distanceUnit = null)))))
    }

    @Test
    fun `with bands supplied, unlabelled steps are zoned by the nearest band to their pace`() {
        val unlabelledT = tRep(bands.t).copy(label = null)
        val strides = LeafStep(null, 20, null, null, bands.r, StepIntensity.ACTIVE)

        assertEquals(Zone.T, WorkoutClassifier.leafZone(unlabelledT, bands))
        assertEquals(Zone.I, WorkoutClassifier.leafZone(unlabelledT.copy(pace = bands.i), bands))
        assertEquals(Zone.R, WorkoutClassifier.leafZone(strides, bands))
        assertEquals(Zone.STRIDE, WorkoutClassifier.leafZone(strides.copy(label = StepLabels.STRIDES), bands))
        assertEquals(Zone.E, WorkoutClassifier.leafZone(unlabelledT, null))
        val session = workout("T", easy(1.0), RepeatBlock(4, listOf(unlabelledT, jog())))
        val plan = WorkoutClassifier.classify(folder, listOf(session), method, bands, null)
        assertEquals(WorkoutKind.QUALITY, plan.workouts.single().kind)
        assertEquals(bands, plan.bands)
        assertEquals(bands.t, plan.paces[Zone.T])
    }

    @Test
    fun `a distance step without a unit is not fully encodable, as the encoder cannot write it`() {
        val unitless = easy(4.0).copy(distanceUnit = null)

        assertTrue(WorkoutClassifier.isFullyEncodable(WorkoutDoc(listOf(easy(4.0)))))
        assertTrue(!WorkoutClassifier.isFullyEncodable(WorkoutDoc(listOf(unitless))))
        assertTrue(WorkoutClassifier.isFullyEncodable(WorkoutDoc(listOf(unitless.copy(durationSec = 1800)))))
    }

    @Test
    fun `timed pace-less strides and hill sprints are fully encodable, amount-less or other pace-less steps are not (AC 9, 10)`() {
        val strides = LeafStep(StepLabels.STRIDES, 20, null, null, null, StepIntensity.ACTIVE)

        assertTrue(WorkoutClassifier.isFullyEncodable(WorkoutDoc(listOf(easy(4.0), strides))))
        assertTrue(WorkoutClassifier.isFullyEncodable(WorkoutDoc(listOf(strides.copy(label = StepLabels.HILL_SPRINTS)))))
        assertFalse(WorkoutClassifier.isFullyEncodable(WorkoutDoc(listOf(strides.copy(durationSec = null)))))
        assertFalse(
            WorkoutClassifier.isFullyEncodable(
                WorkoutDoc(listOf(strides.copy(durationSec = null, distanceM = 100.0, distanceUnit = DistanceUnit.KM))),
            ),
        )
        assertTrue(WorkoutClassifier.isFullyEncodable(WorkoutDoc(listOf(strides.copy(label = "relaxed strides")))))
        assertFalse(WorkoutClassifier.isFullyEncodable(WorkoutDoc(listOf(strides.copy(label = StepLabels.EASY)))))
        assertFalse(WorkoutClassifier.isFullyEncodable(WorkoutDoc(listOf(easy(4.0).copy(distanceM = null, distanceUnit = null)))))
    }

    @Test
    fun `external builder titles classify without throwing, names kept, long run LONG, time trials not EASY (AC 1, 2)`() {
        val warmUp = easy(1.0).copy(label = StepLabels.WARM_UP)
        val coolDown = easy(1.0).copy(label = StepLabels.COOL_DOWN)
        val timeTrial = LeafStep("5K time trial", null, 5000.0, DistanceUnit.KM, bands.i, StepIntensity.ACTIVE)
        val walk = LeafStep(StepLabels.WALK_BACK, 60, null, null, bands.rest, StepIntensity.REST)
        val strides = LeafStep(StepLabels.STRIDES, 20, null, null, null, StepIntensity.ACTIVE)
        val hills = LeafStep("Hill Sprints", 10, null, null, null, StepIntensity.ACTIVE)
        val threshold = LeafStep(StepLabels.T, 900, null, null, bands.t, StepIntensity.INTERVAL)
        // A half-marathon goal pace, nearest the T band when zoned by pace.
        val goalPace = LeafStep("Goal Pace", null, 3 * METERS_PER_MILE, DistanceUnit.MI, bands.t, StepIntensity.ACTIVE)
        val entries =
            listOf(
                "Long Run 10.0 mi + 3 mi @ Goal Pace" to listOf(easy(10.0).copy(label = null), goalPace),
                "5K Time Trial (target ~22:30)" to listOf(warmUp, timeTrial, coolDown),
                "5K Time Trial" to listOf(warmUp, timeTrial.copy(label = null), coolDown),
                "Easy 4.0 mi + 6 Strides" to listOf(easy(4.0), RepeatBlock(6, listOf(strides, walk))),
                "Easy 4.0 mi + 6 Hill Sprints" to listOf(easy(4.0), RepeatBlock(6, listOf(hills, walk))),
                "2 × 15 min @ Threshold" to listOf(warmUp, RepeatBlock(2, listOf(threshold, jog())), coolDown),
                "Easy 45 min" to listOf(LeafStep(StepLabels.EASY, 2700, null, null, bands.e, StepIntensity.ACTIVE)),
            )
        val workouts =
            entries.mapIndexed { day, (name, steps) ->
                PlanWorkout(day + 1L, FOLDER_ID, day, name, null, WorkoutDoc(steps))
            }

        for (plan in listOf(
            WorkoutClassifier.classify(folder, workouts, method, null),
            WorkoutClassifier.classify(folder, workouts, method, bands, null),
        )) {
            val kinds = plan.workouts.associate { it.workout.name to it.kind }
            assertEquals(entries.map { it.first }, plan.workouts.map { it.workout.name })
            assertEquals(WorkoutKind.LONG, kinds.getValue("Long Run 10.0 mi + 3 mi @ Goal Pace"))
            assertEquals(WorkoutKind.QUALITY, kinds.getValue("5K Time Trial (target ~22:30)"))
            assertEquals(WorkoutKind.QUALITY, kinds.getValue("5K Time Trial"))
        }
        assertFalse(WorkoutClassifier.isFullyLabelled(workouts))
    }

    @Test
    fun `an unpaced step labelled as a time trial makes its workout QUALITY whatever its name (AC 2)`() {
        val trial = LeafStep("5K Time Trial", null, 5000.0, DistanceUnit.KM, null, StepIntensity.ACTIVE)
        val workouts = listOf(PlanWorkout(1L, FOLDER_ID, 5, "Saturday 5K", null, WorkoutDoc(listOf(trial))))

        val plan = WorkoutClassifier.classify(folder, workouts, method, null)

        assertEquals(WorkoutKind.QUALITY, plan.workouts.single().kind)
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
