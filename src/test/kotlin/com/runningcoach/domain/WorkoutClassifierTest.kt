package com.runningcoach.domain

import com.runningcoach.domain.rules.VolumeRules
import com.runningcoach.testing.PlanFixtures
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.DayOfWeek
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
    fun `a read-back Singles walk-back recovery remains REST`() {
        val rep = LeafStep(StepLabels.SUB_T, 180, null, null, bands.subT3, StepIntensity.INTERVAL)
        val walkBack = LeafStep(StepLabels.WALK_BACK, 60, null, null, bands.rest, StepIntensity.REST)

        val classified = classifyOne(workout("Singles sub-T", RepeatBlock(10, listOf(rep, walkBack))))

        assertEquals(Zone.REST, WorkoutClassifier.leafZone(walkBack))
        assertEquals(WorkoutKind.QUALITY, classified.kind)
        assertTrue(classified.zoneTimeSec.getValue(Zone.REST) > 0.0)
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

    @Test
    fun `a taper week's strictly largest easy run stands in for its long run, race week's does not`() {
        // Two label-less weeks of easy 3, 5 and 3 mi, the second holding the race on its Saturday.
        val runs = listOf(0 to 3.0, 2 to 5.0, 3 to 3.0)
        val run = { id: Long, day: Int, step: LeafStep -> PlanWorkout(id, FOLDER_ID, day, "Run", null, WorkoutDoc(listOf(step))) }
        val workouts =
            (0 until 2).flatMap { w -> runs.map { (day, miles) -> run(w * 10L + day, w * 7 + day, easy(miles)) } } +
                run(99, 12, easy(6.2).copy(label = StepLabels.RACE))

        val plan = WorkoutClassifier.classify(folder, workouts, method, start.plusDays(12))

        assertEquals(
            listOf(WorkoutKind.EASY, WorkoutKind.LONG, WorkoutKind.EASY),
            plan.workouts.filter { it.weekIndex == 0 }.map { it.kind },
        )
        assertEquals(
            listOf(WorkoutKind.EASY, WorkoutKind.EASY, WorkoutKind.EASY, WorkoutKind.RACE),
            plan.workouts.filter { it.weekIndex == 1 }.map { it.kind },
        )
    }

    @ParameterizedTest(name = "external={0}")
    @ValueSource(booleans = [true, false])
    fun `an external plan's race week keeps its largest easy run as a long run, which rule 2 judges, and a generated one's does not (RR-4)`(
        external: Boolean,
    ) {
        // A label-less race week (the folder's second): easy 2, 8 and 2 mi before the race on its Saturday.
        val run = { id: Long, day: Int, step: LeafStep -> PlanWorkout(id, FOLDER_ID, day, "Run", null, WorkoutDoc(listOf(step))) }
        val workouts =
            listOf(7 to 2.0, 9 to 8.0, 10 to 2.0).map { (day, miles) -> run(day.toLong(), day, easy(miles)) } +
                run(99, 12, easy(6.2).copy(label = StepLabels.RACE))

        val plan = WorkoutClassifier.classify(folder, workouts, method, start.plusDays(12), external = external)

        assertEquals(external, plan.external)
        assertEquals(
            listOf(WorkoutKind.EASY, if (external) WorkoutKind.LONG else WorkoutKind.EASY, WorkoutKind.EASY, WorkoutKind.RACE),
            plan.workouts.filter { it.weekIndex == 1 }.map { it.kind },
        )
        // Its 8 mi run is over 30% of the race week's 18.2 mi: rule 2 sees it only as an external plan's long run.
        assertEquals(if (external) listOf(1) else emptyList(), WorkoutClassifier.longRunShareViolations(plan))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shareWeeks")
    fun `a long run above the share is exempt only when tied with another run in a week of too few runs (TEST-7)`(
        name: String,
        easyMiles: List<Double>,
        longMiles: Double,
        violates: Boolean,
    ) {
        val runs =
            (easyMiles.map { easy(it) } + easy(longMiles).copy(label = StepLabels.LONG)).mapIndexed { i, step ->
                PlanWorkout(i + 1L, FOLDER_ID, i, "Run", null, WorkoutDoc(listOf(step)))
            }
        val plan = WorkoutClassifier.classify(folder, runs, method, null)

        assertEquals(WorkoutKind.LONG, plan.workouts.last().kind)
        assertEquals(if (violates) listOf(0) else emptyList(), WorkoutClassifier.longRunShareViolations(plan), name)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("generatedPlans")
    fun `classifier week volumes equal the generator's for generated plans (AC 11)`(
        name: String,
        plan: GeneratedPlan,
    ) {
        val (folder, workouts) = readBack(plan)

        val analysed = WorkoutClassifier.classify(folder, workouts, plan.spec.method, plan.spec.raceDate?.toJavaLocalDate())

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
                requestedStartDate = plan.spec.startDate.toJavaLocalDate(),
                raceDate = plan.spec.raceDate?.toJavaLocalDate(),
                futureEvents = null,
                today = PlanFixtures.TODAY,
                scope = VerificationScope.AfterCreate,
            )

        val report = PlanVerifier.verify(input)

        assertTrue(report.passed, "$name: ${report.failing}")
    }

    @Test
    fun `a Sunday lead-in long run takes no exception, so accepted edits verify with no rule 2 flag, as on Monday (AC 134)`() {
        // At twice the minimum ceiling a week's easy runs are long enough that trimming them to a mile breaks the share.
        val mondayPlan = PlanFixtures.plan(PlanFixtures.request(method, longRunDay = DayOfWeek.SUNDAY), 2.0)
        val sundayPlan =
            PlanGenerator.generate(
                mondayPlan.spec.copy(
                    startDate =
                        mondayPlan.spec.startDate
                            .toJavaLocalDate()
                            .plusDays(6)
                            .toKotlinLocalDate(),
                ),
            )
        // The Sunday lead-in is its long run alone: 100 % of its week.
        assertEquals(listOf(WorkoutKind.LONG), sundayPlan.workouts.filter { it.weekIndex == 0 }.map { it.kind })
        // Accepted rule-1 trims of full weeks' easy runs, enough that the Monday plan then has the 2 violating full weeks
        // the allowance exempts; the last trim is the accept under test. Both plans get the same full-week trims.
        val (mondayFolder, mondayWorkouts) = readBack(mondayPlan)
        val generated = analysed(mondayFolder, mondayWorkouts, mondayPlan)
        val trims = listOf(2, 5).take(2 - WorkoutClassifier.longRunShareViolations(generated).size)

        val outcomes =
            listOf(mondayPlan, sundayPlan).map { plan ->
                val (folder, workouts) = readBack(plan)
                val day =
                    plan.spec.startDate
                        .toJavaLocalDate()
                        .dayOfWeek
                val pre = trims.dropLast(1).fold(workouts) { edited, week -> trimEasy(plan, edited, week) }
                val post = trimEasy(plan, pre, trims.last())
                val preCount = WorkoutClassifier.longRunShareViolations(analysed(folder, pre, plan)).size
                val scope = VerificationScope.AfterAccept(post.first { it !in pre }.id, preCount, folder.startDate?.toJavaLocalDate())
                val start = plan.spec.startDate.toJavaLocalDate()
                val input =
                    VerificationInput(
                        folder,
                        post,
                        post.size,
                        method,
                        null,
                        start,
                        plan.spec.raceDate?.toJavaLocalDate(),
                        null,
                        folder.startDate!!.toJavaLocalDate(),
                        scope,
                    )
                val edited = analysed(folder, post, plan)

                val report = PlanVerifier.verify(input)

                assertTrue(report.passed, "$day: ${report.failing}")
                assertEquals(
                    emptyList(),
                    VolumeRules.rule2(RuleFixtures.input(edited, today = folder.startDate!!.toJavaLocalDate())),
                    "$day",
                )
                // Counted from an unknown start, the Sunday lead-in would spend one of the exceptions.
                val unknownStart = WorkoutClassifier.classify(folder, post, method, plan.spec.raceDate?.toJavaLocalDate())
                val violations = WorkoutClassifier.longRunShareViolations(edited)
                assertEquals(plan.spec.leadInWeeks, WorkoutClassifier.longRunShareViolations(unknownStart).size - violations.size, "$day")
                violations.map { i -> plan.weeks.single { it.index == i }.fullWeek }
            }

        assertEquals(2, outcomes.first().size, "${outcomes.first()}")
        assertEquals(outcomes.first(), outcomes.last())
    }

    /** [workouts] of [plan] read back from [folder] and classified from the plan's stored start date. */
    private fun analysed(
        folder: FolderSnapshot,
        workouts: List<PlanWorkout>,
        plan: GeneratedPlan,
    ) = WorkoutClassifier.classify(
        folder,
        workouts,
        method,
        plan.spec.raceDate?.toJavaLocalDate(),
        requestedStartDate = plan.spec.startDate.toJavaLocalDate(),
    )

    /** [workouts] with full week [fullWeek]'s easy runs of [plan] trimmed to 1 mi each and retitled to match. */
    private fun trimEasy(
        plan: GeneratedPlan,
        workouts: List<PlanWorkout>,
        fullWeek: Int,
    ): List<PlanWorkout> {
        val index = plan.weeks.single { it.fullWeek == fullWeek }.index
        // readBack numbers workouts from 1 in the plan's day order.
        val ids =
            plan.workouts
                .withIndex()
                .filter { (_, w) -> w.weekIndex == index && w.kind == WorkoutKind.EASY }
                .map { it.index + 1L }
        check(ids.isNotEmpty()) { "full week $fullWeek has no easy run" }
        val steps = listOf(easy(1.0))
        val trimmed = PlanWorkout(0, FOLDER_ID, 0, TitleDeriver.derive(WorkoutDoc(steps), null, method.titleStyle), null, WorkoutDoc(steps))
        return workouts.map { if (it.id in ids) trimmed.copy(id = it.id, day = it.day) else it }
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

    @Test
    fun `the Singles 5 mi fixture has a full week of two tied runs above the share, so it exercises the exemption`() {
        val plan = lowVolumePlan(SinglesMethod())
        val singles = plan.spec.method
        val exempt =
            (plan.spec.weekIndex(1) until plan.spec.weeks - 1).filter { week ->
                val runs = plan.workouts.filter { it.weekIndex == week }
                val long = runs.singleOrNull { it.kind == WorkoutKind.LONG } ?: return@filter false
                !singles.longRunShareBinds(runs.size) && long.volume > singles.longRunMaxShare * runs.sumOf { it.volume }
            }

        assertTrue(exempt.isNotEmpty(), "no exempt week in ${plan.weeks}")
    }

    companion object {
        private const val VDOT = 50.0
        private const val FOLDER_ID = 77L

        /** [plan] as intervals.icu returns it: dated from its folder Monday, ids ascending in day order, steps parsed back unchanged. */
        fun readBack(plan: GeneratedPlan): Pair<FolderSnapshot, List<PlanWorkout>> =
            FolderSnapshot(FOLDER_ID, plan.spec.name, plan.spec.folderStart.toJavaLocalDate()) to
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
                // Weeks that drop easy runs, Singles' down to two that split the week evenly, read back with no rule 2 flag.
                Arguments.of("Daniels 5 mi", lowVolumePlan(DanielsMethod())),
                Arguments.of("Singles 5 mi", lowVolumePlan(SinglesMethod())),
            )

        @JvmStatic
        fun shareWeeks(): List<Arguments> =
            listOf(
                Arguments.of("2 runs, tied, 50%", listOf(2.0), 2.0, false),
                Arguments.of("2 runs, 3 mi long and 1 mi easy, 75%", listOf(1.0), 3.0, true),
                Arguments.of("3 runs 4/4/1 mi, long tied, 44%", listOf(4.0, 1.0), 4.0, true),
            )

        private fun lowVolumePlan(method: TrainingMethod): GeneratedPlan {
            val request = PlanFixtures.requestAtMiles(method, miles = 5, weeks = 12, runsPerWeek = 5, raceDistanceM = FIVE_K_M)
            return PlanGenerator.generate((PlanRequestValidator.validate(request) as PlanValidation.Ok).spec)
        }
    }
}
