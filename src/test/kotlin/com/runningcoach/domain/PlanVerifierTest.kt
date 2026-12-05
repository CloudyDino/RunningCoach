package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.withBasis
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlanVerifierTest {
    private val method = DanielsMethod()
    private val bands = method.bands(VDOT)
    private val start = LocalDate.of(2027, 3, 1)
    private val today = start.plusDays(1)
    private val raceDay = 19
    private val folder = FolderSnapshot(FOLDER_ID, "Spring", start)

    private fun easy(miles: Double) =
        LeafStep(StepLabels.EASY, null, miles * METERS_PER_MILE, DistanceUnit.MI, bands.e, StepIntensity.ACTIVE)

    private fun long(miles: Double) = easy(miles).copy(label = StepLabels.LONG)

    private val race = LeafStep(StepLabels.RACE, null, TEN_K_M, DistanceUnit.KM, method.raceBand(VDOT, TEN_K_M), StepIntensity.INTERVAL)

    /** Three 4 mi easy runs and a [longMiles] long run on Sunday: 5 mi is 29% of the week, 6 mi 33%, 7 mi 37%. */
    private fun trainingWeek(
        index: Int,
        longMiles: Double,
    ): List<Pair<Int, LeafStep>> =
        listOf(0 to easy(4.0), 1 to easy(4.0), 3 to easy(4.0), 6 to long(longMiles)).map { (day, step) -> index * 7 + day to step }

    /** Single-step workouts titled from their steps, ids ascending with day. */
    private fun workouts(steps: List<Pair<Int, LeafStep>>): List<PlanWorkout> =
        steps.sortedBy { it.first }.mapIndexed { i, (day, step) ->
            val doc = WorkoutDoc(listOf(step))
            PlanWorkout(i + 1L, FOLDER_ID, day, TitleDeriver.derive(doc, null, TitleStyle.DISTANCE), null, doc)
        }

    private val plan = workouts(trainingWeek(0, 5.0) + trainingWeek(1, 5.0) + listOf(14 to easy(3.0), raceDay to race))

    private fun eventsFor(workouts: List<PlanWorkout>) =
        workouts
            .filter { start.plusDays(it.day.toLong()) >= today }
            .map { CalendarEvent(100 + it.id, CalendarEvent.WORKOUT, start.plusDays(it.day.toLong()), it.name, FOLDER_ID, it.id) }

    private fun input(workouts: List<PlanWorkout> = plan) =
        VerificationInput(
            folder = folder,
            workouts = workouts,
            expectedWorkoutCount = workouts.size,
            method = method,
            appliedPlan = AppliedPlanRef(FOLDER_ID, start),
            requestedStartDate = start,
            raceDate = start.plusDays(raceDay.toLong()),
            futureEvents = eventsFor(workouts),
            today = today,
            scope = VerificationScope.AfterCreate,
        )

    private fun accept(
        writtenWorkoutId: Long = 1,
        preEditLongRunFlagged: Int = 0,
    ) = VerificationScope.AfterAccept(writtenWorkoutId, preEditLongRunFlagged, start)

    private fun check(
        input: VerificationInput,
        name: String,
    ): CheckResult {
        val report = PlanVerifier.verify(input)
        assertEquals(ALL_CHECKS, report.checks.map { it.name })
        return report.checks.single { it.name == name }
    }

    private fun renamed(
        workouts: List<PlanWorkout>,
        id: Long,
    ) = workouts.map { if (it.id == id) it.copy(name = "Tempo Tuesday") else it }

    @Test
    fun `the report lists nine named checks in order with non-empty details and passes a sound plan (AC 13)`() {
        val report = PlanVerifier.verify(input())

        assertEquals(ALL_CHECKS, report.checks.map { it.name })
        assertTrue(report.checks.all { it.detail.isNotEmpty() })
        assertTrue(report.passed, report.failing.toString())
        assertTrue(report.checks.all { it.status == CheckStatus.PASS })
    }

    @Test
    fun `workout-count fails when the folder's workout count differs from the expected count (AC 14)`() {
        val otherFolder = plan.first().copy(id = 99, folderId = FOLDER_ID + 1)

        assertEquals(
            CheckStatus.PASS,
            check(input(plan + otherFolder).copy(expectedWorkoutCount = plan.size), CheckNames.WORKOUT_COUNT).status,
        )
        val failed = PlanVerifier.verify(input().copy(expectedWorkoutCount = plan.size + 1))
        assertEquals(listOf(CheckNames.WORKOUT_COUNT), failed.failing.map { it.name })
        assertTrue(!failed.passed)
    }

    @Test
    fun `start-alignment compares with the applied plan, requested or pre-edit start and names which (AC 15)`() {
        val later = start.plusWeeks(1)
        val applied = check(input().copy(appliedPlan = AppliedPlanRef(FOLDER_ID, later)), CheckNames.START_ALIGNMENT)
        val requested =
            check(input().copy(appliedPlan = AppliedPlanRef(FOLDER_ID + 1, start), requestedStartDate = later), CheckNames.START_ALIGNMENT)
        val preEdit =
            check(
                input().copy(appliedPlan = null, requestedStartDate = start, scope = VerificationScope.AfterAccept(1, 0, later)),
                CheckNames.START_ALIGNMENT,
            )

        assertEquals(CheckStatus.FAIL, applied.status)
        assertTrue("training_plan_start_date" in applied.detail, applied.detail)
        assertEquals(CheckStatus.FAIL, requested.status)
        assertTrue("requested start date" in requested.detail, requested.detail)
        assertEquals(CheckStatus.FAIL, preEdit.status)
        assertTrue("pre-edit start date" in preEdit.detail, preEdit.detail)

        val appliedOverPreEdit = check(input().copy(scope = VerificationScope.AfterAccept(1, 0, later)), CheckNames.START_ALIGNMENT)
        assertEquals(CheckStatus.PASS, appliedOverPreEdit.status, appliedOverPreEdit.detail)
        assertTrue("training_plan_start_date" in appliedOverPreEdit.detail, appliedOverPreEdit.detail)
    }

    @Test
    fun `start-alignment passes on the Monday on or before the stored start date and fails on any other (AC 136, 137)`() {
        val thursday = start.plusDays(3)
        val nextThursday = thursday.plusWeeks(1)

        val sameWeek = check(input().copy(requestedStartDate = thursday), CheckNames.START_ALIGNMENT)
        val nextWeek = check(input().copy(requestedStartDate = nextThursday), CheckNames.START_ALIGNMENT)
        val noneStored = check(input().copy(requestedStartDate = null, appliedPlan = null), CheckNames.START_ALIGNMENT)

        assertEquals(CheckStatus.PASS, sameWeek.status, sameWeek.detail)
        assertEquals(CheckStatus.FAIL, nextWeek.status, nextWeek.detail)
        assertTrue("$nextThursday" in nextWeek.detail, nextWeek.detail)
        assertEquals(CheckStatus.PASS, noneStored.status, noneStored.detail)
    }

    @Test
    fun `calendar never reports a plan day before the stored start date as missing (AC 138)`() {
        val wednesday = start.plusDays(2)
        // Monday and Tuesday are plan days from today on, but the athlete starts on Wednesday: no events before it.
        val fromWednesday = eventsFor(plan).filter { it.date >= wednesday }
        val partial = input().copy(today = start, requestedStartDate = wednesday, futureEvents = fromWednesday)

        val skipped = check(partial, CheckNames.CALENDAR)
        val fromMonday = check(partial.copy(requestedStartDate = start), CheckNames.CALENDAR)

        assertEquals(CheckStatus.PASS, skipped.status, skipped.detail)
        assertEquals(CheckStatus.FAIL, fromMonday.status, fromMonday.detail)
        assertTrue("missing" in fromMonday.detail, fromMonday.detail)
    }

    @Test
    fun `start-alignment fails when the folder start is not a Monday or is absent (AC 16)`() {
        val tuesdayStart = start.plusDays(1)
        val tuesday = input().copy(folder = folder.copy(startDate = tuesdayStart), appliedPlan = AppliedPlanRef(FOLDER_ID, tuesdayStart))
        val tuesdayResult = check(tuesday, CheckNames.START_ALIGNMENT)

        assertEquals(CheckStatus.FAIL, tuesdayResult.status)
        assertTrue("not a Monday" in tuesdayResult.detail, tuesdayResult.detail)
        assertEquals(CheckStatus.FAIL, check(input().copy(folder = folder.copy(startDate = null)), CheckNames.START_ALIGNMENT).status)
    }

    @Test
    fun `id-order fails when a later workout has a smaller id than an earlier one (AC 17)`() {
        val swapped =
            plan.map {
                if (it.id == 2L) {
                    it.copy(id = 3)
                } else if (it.id == 3L) {
                    it.copy(id = 2)
                } else {
                    it
                }
            }

        assertEquals(CheckStatus.FAIL, check(input(swapped), CheckNames.ID_ORDER).status)
    }

    @Test
    fun `title fails when a workout's derived title differs from its name (AC 18)`() {
        val result = check(input(renamed(plan, 3)), CheckNames.TITLE)

        assertEquals(CheckStatus.FAIL, result.status)
        assertTrue("Tempo Tuesday" in result.detail, result.detail)
    }

    @Test
    fun `duration fails on a step with neither duration nor distance and on a workout with no doc (AC 19)`() {
        val noAmount = plan.map { if (it.id == 2L) it.copy(doc = WorkoutDoc(listOf(easy(4.0).copy(distanceM = null)))) else it }
        val noDoc = plan.map { if (it.id == 2L) it.copy(doc = null) else it }

        assertEquals(CheckStatus.FAIL, check(input(noAmount), CheckNames.DURATION).status)
        assertEquals(CheckStatus.FAIL, check(input(noDoc), CheckNames.DURATION).status)
    }

    @Test
    fun `duration and pace-target fail a workout whose doc has no steps`() {
        val noSteps = input(plan.map { if (it.id == 2L) it.copy(doc = WorkoutDoc(emptyList())) else it })

        assertEquals(CheckStatus.FAIL, check(noSteps, CheckNames.DURATION).status)
        assertEquals(CheckStatus.FAIL, check(noSteps, CheckNames.PACE_TARGET).status)
    }

    @Test
    fun `pace-target fails on a step with no pace and on a workout with no doc (AC 20)`() {
        val noPace = plan.map { if (it.id == 2L) it.copy(doc = WorkoutDoc(listOf(easy(4.0).copy(pace = null)))) else it }
        val noDoc = plan.map { if (it.id == 2L) it.copy(doc = null) else it }

        assertEquals(CheckStatus.FAIL, check(input(noPace), CheckNames.PACE_TARGET).status)
        assertEquals(CheckStatus.FAIL, check(input(noDoc), CheckNames.PACE_TARGET).status)
    }

    @Test
    fun `pace-target needs a zone label without bands, but only a pace when the bands are supplied`() {
        val unlabelled = plan.map { if (it.id == 2L) it.copy(doc = WorkoutDoc(listOf(easy(4.0).copy(label = null)))) else it }

        assertEquals(CheckStatus.FAIL, check(input(unlabelled), CheckNames.PACE_TARGET).status)
        assertEquals(CheckStatus.PASS, check(input(unlabelled).copy(bands = bands), CheckNames.PACE_TARGET).status)
    }

    @Test
    fun `an external plan's long-run, title and pace-target breaches are INFO, never FAIL (AC 3)`() {
        val breaching =
            renamed(workouts(trainingWeek(0, 7.0) + trainingWeek(1, 7.0) + listOf(14 to easy(3.0), raceDay to race)), 3)
                .map { if (it.id == 2L) it.copy(doc = WorkoutDoc(listOf(easy(4.0).copy(pace = null)))) else it }
        val ruleChecks = listOf(CheckNames.TITLE, CheckNames.PACE_TARGET, CheckNames.LONG_RUN)

        val own = PlanVerifier.verify(input(breaching))
        val external = PlanVerifier.verify(input(breaching).copy(external = true))

        assertEquals(ruleChecks.toSet(), own.failing.map { it.name }.toSet())
        assertTrue(external.passed, external.failing.toString())
        assertEquals(
            ruleChecks.toSet(),
            external.checks
                .filter { it.status == CheckStatus.INFO }
                .map { it.name }
                .toSet(),
        )
        assertEquals(own.checks.map { it.detail }, external.checks.map { it.detail })
    }

    @Test
    fun `an external folder starting on a Wednesday still fails start-alignment (AC 4)`() {
        val wednesday = start.plusDays(2)
        val external =
            input().copy(folder = folder.copy(startDate = wednesday), appliedPlan = AppliedPlanRef(FOLDER_ID, wednesday), external = true)

        assertEquals(CheckStatus.FAIL, check(external, CheckNames.START_ALIGNMENT).status)
        assertTrue(CheckNames.START_ALIGNMENT in PlanVerifier.verify(external).failing.map { it.name })
    }

    @Test
    fun `AfterCreate long-run allows two non-consecutive exceptions, earliest first, and skips an unknown method (AC 21)`() {
        fun longRun(vararg longMiles: Double) =
            check(input(workouts(longMiles.withIndex().flatMap { (i, miles) -> trainingWeek(i, miles) })), CheckNames.LONG_RUN)

        assertEquals(CheckStatus.PASS, longRun(7.0, 5.0, 7.0, 5.0).status)
        assertEquals(CheckStatus.FAIL, longRun(7.0, 7.0, 5.0, 5.0).status)
        assertEquals(CheckStatus.FAIL, longRun(7.0, 5.0, 7.0, 5.0, 7.0).status)
        val unknown = check(input().copy(method = null), CheckNames.LONG_RUN)
        assertEquals(CheckStatus.SKIPPED, unknown.status)
        assertTrue(unknown.detail.isNotEmpty())
    }

    @Test
    fun `race-date fails when the race is off the goal date and skips without a goal date (AC 22)`() {
        val moved = plan.map { if (it.day == raceDay) it.copy(day = raceDay - 1) else it }
        val noGoal = check(input().copy(raceDate = null), CheckNames.RACE_DATE)

        assertEquals(CheckStatus.FAIL, check(input(moved).copy(futureEvents = eventsFor(plan)), CheckNames.RACE_DATE).status)
        assertEquals(CheckStatus.SKIPPED, noGoal.status)
        assertTrue(noGoal.detail.isNotEmpty())

        val easyDoc = WorkoutDoc(listOf(easy(3.0)))
        val replaced =
            plan.map {
                if (it.day == raceDay) it.copy(name = TitleDeriver.derive(easyDoc, null, TitleStyle.DISTANCE), doc = easyDoc) else it
            }
        assertEquals(CheckStatus.FAIL, check(input(replaced), CheckNames.RACE_DATE).status)

        val zonedDoc = WorkoutDoc(listOf(race.copy(label = StepLabels.T)))
        val zoned = plan.map { if (it.day == raceDay) it.copy(name = "Spring 10K", doc = zonedDoc) else it }
        val zonedResult = check(input(zoned), CheckNames.RACE_DATE)
        assertEquals(CheckStatus.PASS, zonedResult.status, zonedResult.detail)
    }

    @Test
    fun `calendar lists missing, stale and duplicate future events and skips a plan not applied (AC 23)`() {
        val events = eventsFor(plan)
        val pastEvent = CalendarEvent(1, CalendarEvent.WORKOUT, start, "Old name", FOLDER_ID, 1)
        val otherFolder = CalendarEvent(2, CalendarEvent.WORKOUT, today, "Elsewhere", FOLDER_ID + 1, null)
        val changed =
            events.drop(1) +
                events[1].copy(id = 500) +
                CalendarEvent(501, CalendarEvent.WORKOUT, today, "Stale run", FOLDER_ID, null) +
                pastEvent +
                otherFolder

        val result = check(input().copy(futureEvents = changed), CheckNames.CALENDAR)
        val notApplied = check(input().copy(appliedPlan = AppliedPlanRef(FOLDER_ID + 1, start)), CheckNames.CALENDAR)

        assertEquals(CheckStatus.PASS, check(input().copy(futureEvents = events + pastEvent + otherFolder), CheckNames.CALENDAR).status)
        assertEquals(CheckStatus.FAIL, result.status)
        assertTrue(
            listOf("missing '${events[0].name}'", "stale 'Stale run'", "duplicate '${events[1].name}'").all {
                it in result.detail
            },
            result.detail,
        )
        assertEquals(CheckResult(CheckNames.CALENDAR, CheckStatus.SKIPPED, "plan not applied"), notApplied)
    }

    @Test
    fun `three non-consecutive 33 percent long runs pass at 35 percent and fail at 30 percent (AC 24)`() {
        val weeks = workouts(listOf(6.0, 5.0, 6.0, 5.0, 6.0).withIndex().flatMap { (i, miles) -> trainingWeek(i, miles) })

        assertEquals(CheckStatus.PASS, check(input(weeks), CheckNames.LONG_RUN).status)
        assertEquals(CheckStatus.FAIL, check(input(weeks).copy(method = DanielsMethod(longRunMaxShare = 0.30)), CheckNames.LONG_RUN).status)
    }

    @Test
    fun `AfterAccept title, duration and pace-target check only the written workout (AC 25)`() {
        val untouchedRenamed = input(renamed(plan, 3)).copy(scope = accept(writtenWorkoutId = 2))
        val writtenRenamed = input(renamed(plan, 3)).copy(scope = accept(writtenWorkoutId = 3))
        val untouchedNoDoc = input(plan.map { if (it.id == 3L) it.copy(doc = null) else it }).copy(scope = accept(writtenWorkoutId = 2))

        assertEquals(CheckStatus.PASS, check(untouchedRenamed, CheckNames.TITLE).status)
        assertEquals(CheckStatus.FAIL, check(writtenRenamed, CheckNames.TITLE).status)
        assertEquals(CheckStatus.PASS, check(untouchedNoDoc, CheckNames.DURATION).status)
        assertEquals(CheckStatus.PASS, check(untouchedNoDoc, CheckNames.PACE_TARGET).status)
        val writtenNoDoc = untouchedNoDoc.copy(scope = accept(writtenWorkoutId = 3))
        assertEquals(CheckStatus.FAIL, check(writtenNoDoc, CheckNames.DURATION).status)
        assertEquals(CheckStatus.FAIL, check(writtenNoDoc, CheckNames.PACE_TARGET).status)
    }

    @Test
    fun `AfterAccept long-run fails only above the larger of the pre-edit flagged count and the allowance (AC 26)`() {
        val threeViolations = input(workouts(listOf(7.0, 5.0, 7.0, 5.0, 7.0).withIndex().flatMap { (i, miles) -> trainingWeek(i, miles) }))

        assertEquals(CheckStatus.FAIL, check(threeViolations.copy(scope = accept(preEditLongRunFlagged = 1)), CheckNames.LONG_RUN).status)
        assertEquals(CheckStatus.PASS, check(threeViolations.copy(scope = accept(preEditLongRunFlagged = 3)), CheckNames.LONG_RUN).status)

        // Two adjacent violations fail AfterCreate (one is flagged) but sit within the allowance after an accept.
        val twoAdjacent = input(workouts(listOf(7.0, 7.0, 5.0).withIndex().flatMap { (i, miles) -> trainingWeek(i, miles) }))
        assertEquals(CheckStatus.FAIL, check(twoAdjacent, CheckNames.LONG_RUN).status)
        assertEquals(CheckStatus.PASS, check(twoAdjacent.copy(scope = accept(preEditLongRunFlagged = 0)), CheckNames.LONG_RUN).status)
    }

    @Test
    fun `every SKIPPED check has a reason and folder-wide checks run in both scopes (AC 27)`() {
        val bare =
            input().copy(folder = folder.copy(startDate = null), method = null, raceDate = null, appliedPlan = null, scope = accept())
        val skipped = PlanVerifier.verify(bare).checks.filter { it.status == CheckStatus.SKIPPED }

        assertEquals(listOf(CheckNames.TITLE, CheckNames.LONG_RUN, CheckNames.RACE_DATE, CheckNames.CALENDAR), skipped.map { it.name })
        assertTrue(skipped.all { it.detail.isNotBlank() })

        val swapped =
            plan.map {
                if (it.id == 4L) {
                    it.copy(id = 5)
                } else if (it.id == 5L) {
                    it.copy(id = 4)
                } else {
                    it
                }
            }
        val missingEvent = input().copy(futureEvents = eventsFor(plan).dropLast(1))
        for (scope in listOf(VerificationScope.AfterCreate, accept(writtenWorkoutId = 1))) {
            assertEquals(CheckStatus.FAIL, check(input().copy(expectedWorkoutCount = 1, scope = scope), CheckNames.WORKOUT_COUNT).status)
            assertEquals(CheckStatus.FAIL, check(input(swapped).copy(scope = scope), CheckNames.ID_ORDER).status)
            assertEquals(
                CheckStatus.FAIL,
                check(
                    input().copy(requestedStartDate = null, appliedPlan = AppliedPlanRef(FOLDER_ID, today), scope = scope),
                    CheckNames.START_ALIGNMENT,
                ).status,
            )
            assertEquals(CheckStatus.FAIL, check(missingEvent.copy(scope = scope), CheckNames.CALENDAR).status)
            assertEquals(CheckStatus.PASS, check(input().copy(scope = scope), CheckNames.CALENDAR).status)
        }
    }

    @Test
    fun `preWrite verifies a generated plan as created, and fails one whose race left race day (AC 179)`() {
        val generated = PlanFixtures.plan(PlanFixtures.request(method, downWeekEvery = method.defaultDownWeekEvery), 1.5)
        val race = generated.workouts.single { it.kind == WorkoutKind.RACE }
        val moved = generated.copy(workouts = generated.workouts.map { if (it === race) it.copy(day = it.day - 1) else it })

        val report = PlanVerifier.preWrite(generated, PlanFixtures.TODAY)

        assertEquals(ALL_CHECKS, report.checks.map { it.name })
        assertEquals(listOf(CheckNames.CALENDAR), report.checks.filter { it.status != CheckStatus.PASS }.map { it.name })
        assertEquals(listOf(CheckNames.RACE_DATE), PlanVerifier.preWrite(moved, PlanFixtures.TODAY).failing.map { it.name })
    }

    @Test
    fun `a written Base, Maintenance or Post-race plan skips the race-date check, passes the workout count and fails nothing (AC 132)`() {
        val athlete = { request: PlanRequest ->
            request.withBasis {
                copy(
                    currentVolume = PlanFixtures.athleteVolume(method),
                    recentLongestRun = PlanFixtures.athleteLongestRun(method),
                )
            }
        }
        val requests =
            listOf(
                athlete(PlanFixtures.request(method, planType = PlanType.BASE, baseWeeks = 10)),
                athlete(PlanFixtures.request(method, planType = PlanType.MAINTENANCE)),
                PlanFixtures.postRaceRequest(method, MARATHON_M),
            )
        for (request in requests) {
            val plan = PlanFixtures.generate(request)
            val written = plan.written().map { it.copy(folderId = FOLDER_ID) }
            // As read back after the create: zoned by labels, with the record's null race date.
            val report =
                PlanVerifier.verify(
                    VerificationInput(
                        folder = FolderSnapshot(FOLDER_ID, plan.spec.name, plan.spec.folderStart),
                        workouts = written,
                        expectedWorkoutCount = written.size,
                        method = method,
                        appliedPlan = null,
                        requestedStartDate = plan.spec.startDate,
                        raceDate = null,
                        futureEvents = null,
                        today = PlanFixtures.TODAY,
                        scope = VerificationScope.AfterCreate,
                    ),
                )
            val status = report.checks.associate { it.name to it.status }

            assertEquals(CheckStatus.SKIPPED, status[CheckNames.RACE_DATE], "${request.goal.type}")
            assertEquals(CheckStatus.PASS, status[CheckNames.WORKOUT_COUNT], "${request.goal.type}")
            assertEquals(emptyList(), report.failing, "${request.goal.type}")
        }
    }

    private companion object {
        const val VDOT = 50.0
        const val FOLDER_ID = 42L
        val ALL_CHECKS =
            listOf("workout-count", "start-alignment", "id-order", "title", "duration", "pace-target", "long-run", "race-date", "calendar")
    }
}
