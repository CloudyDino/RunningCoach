package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.withBasis
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private fun LocalDate.plusDays(days: Long): LocalDate = plus(days, DateTimeUnit.DAY)

private fun LocalDate.minusDays(days: Long): LocalDate = plus(-days, DateTimeUnit.DAY)

private fun LocalDate.plusWeeks(weeks: Long): LocalDate = plus(weeks * 7, DateTimeUnit.DAY)

class PlanVerifierTest {
    private val method = DanielsMethod()
    private val bands = method.bands(VDOT)
    private val start = LocalDate(2027, 3, 1)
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
            .map {
                CalendarEvent(
                    100 + it.id,
                    CalendarEvent.WORKOUT,
                    start.plusDays(it.day.toLong()),
                    it.name,
                    FOLDER_ID,
                    it.id,
                )
            }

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
    fun `availability AC 112 a recorded deleted workout its folder still holds fails no workout-count, id-order or calendar check`() {
        // Thursday of week 2, an easy run: its event is gone, its folder workout is not.
        val deleted = plan.single { it.day == 8 }
        val kept = plan - deleted
        val folderStill =
            input().copy(expectedWorkoutCount = kept.size, futureEvents = eventsFor(kept), deletedWorkoutIds = setOf(deleted.id))
        val unrecorded = folderStill.copy(deletedWorkoutIds = emptySet())

        for (name in listOf(CheckNames.WORKOUT_COUNT, CheckNames.ID_ORDER, CheckNames.CALENDAR)) {
            assertEquals(CheckStatus.PASS, check(folderStill, name).status, name)
        }
        assertEquals(CheckStatus.FAIL, check(unrecorded, CheckNames.WORKOUT_COUNT).status)
        assertEquals(CheckStatus.FAIL, check(unrecorded, CheckNames.CALENDAR).status)
    }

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
        val tuesday =
            input().copy(
                folder = folder.copy(startDate = tuesdayStart),
                appliedPlan = AppliedPlanRef(FOLDER_ID, tuesdayStart),
            )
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
    fun `title fails a rep session named in metres from 1 km, stating the title its steps derive`() {
        val reps = RepeatBlock(5, listOf(LeafStep(StepLabels.I, 240, 1000.0, DistanceUnit.KM, bands.i, StepIntensity.INTERVAL)))

        fun named(name: String) = plan.map { if (it.id == 2L) it.copy(name = name, doc = WorkoutDoc(listOf(reps))) else it }

        assertEquals(CheckStatus.PASS, check(input(named("5 x 1 km @ Interval")), CheckNames.TITLE).status)
        for (name in listOf("5 x 1000 m @ Interval", "5 x 800 m @ Interval")) {
            val wrong = check(input(named(name)), CheckNames.TITLE)
            assertEquals(CheckStatus.FAIL, wrong.status, name)
            assertTrue("derives '5 x 1 km @ Interval'" in wrong.detail, wrong.detail)
        }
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
        val ruleChecks = listOf(CheckNames.TITLE, CheckNames.PACE_TARGET, CheckNames.LONG_RUN, CheckNames.RUN_SPIKES)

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
            input().copy(
                folder = folder.copy(startDate = wednesday),
                appliedPlan = AppliedPlanRef(FOLDER_ID, wednesday),
                external = true,
            )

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
    fun `AfterAccept of several workouts fails title, duration and pace-target naming only a written workout missing from the folder`() {
        val both = VerificationScope.AfterAccept(setOf(2L, 3L), 0, start)
        val missing = input(plan.filterNot { it.id == 3L }).copy(scope = both)

        for (name in listOf(CheckNames.TITLE, CheckNames.DURATION, CheckNames.PACE_TARGET)) {
            val result = check(missing, name)
            assertEquals(CheckStatus.FAIL, result.status, name)
            assertEquals("written workout 3 not in the folder", result.detail, name)
            assertEquals(CheckStatus.PASS, check(input().copy(scope = both), name).status, name)
        }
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
        val generated = PlanFixtures.plan(PlanFixtures.request(method, downWeekEvery = 3), 1.5)
        val race = generated.workouts.single { it.kind == WorkoutKind.RACE }
        val moved = generated.copy(workouts = generated.workouts.map { if (it === race) it.copy(day = it.day - 1) else it })

        val report = PlanVerifier.preWrite(generated, PlanFixtures.TODAY.toKotlinLocalDate())

        assertEquals(ALL_CHECKS, report.checks.map { it.name })
        assertEquals(
            listOf(CheckNames.RUN_SPIKES, CheckNames.CALENDAR),
            report.checks.filter { it.status != CheckStatus.PASS }.map { it.name },
        )
        assertEquals(
            listOf(CheckNames.RACE_DATE),
            PlanVerifier.preWrite(moved, PlanFixtures.TODAY.toKotlinLocalDate()).failing.map { it.name },
        )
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
                        today = PlanFixtures.TODAY.toKotlinLocalDate(),
                        scope = VerificationScope.AfterCreate,
                    ),
                )
            val status = report.checks.associate { it.name to it.status }

            assertEquals(CheckStatus.SKIPPED, status[CheckNames.RACE_DATE], "${request.goal.type}")
            assertEquals(CheckStatus.PASS, status[CheckNames.WORKOUT_COUNT], "${request.goal.type}")
            assertEquals(emptyList(), report.failing, "${request.goal.type}")
        }
    }

    /** [plan] with workout [id] on [day] instead. */
    private fun movedTo(
        id: Long,
        day: Int,
    ) = plan.map { if (it.id == id) it.copy(day = day) else it }

    private fun dayOf(day: Int): LocalDate = start.plusDays(day.toLong())

    @Test
    fun `move AC 106 to 108 id-order leaves out only the workouts the record lists as moved`() {
        // Workout 2 moved from Tuesday of week 0 to Tuesday of week 1, after workout 6.
        val moved = input(movedTo(2, 8)).copy(futureEvents = null)

        val listed = check(moved.copy(movedWorkoutIds = setOf(2)), CheckNames.ID_ORDER)
        assertEquals(CheckStatus.PASS, listed.status)
        assertTrue("moved workouts 2 left out" in listed.detail, listed.detail)
        assertEquals(CheckStatus.FAIL, check(moved, CheckNames.ID_ORDER).status)
        assertEquals(CheckStatus.FAIL, check(moved.copy(movedWorkoutIds = setOf(9)), CheckNames.ID_ORDER).status)
    }

    @Test
    fun `move AC 118 and 119 each stored deviation is one INFO check with its date, label and reason, none without`() {
        val deviations =
            listOf(
                AcceptedDeviation(2, dayOf(1), "Limited day", null, "Short lunch run"),
                AcceptedDeviation(5, dayOf(2), "Unavailable day", null, "Moved since"),
            )

        val report = PlanVerifier.verify(input().copy(acceptedDeviations = deviations))

        val accepted = report.checks.filter { it.name == CheckNames.ACCEPTED_DEVIATION }
        assertEquals(listOf(CheckStatus.INFO, CheckStatus.INFO), accepted.map { it.status })
        assertEquals("workout 2 on ${dayOf(1)}: Limited day — Short lunch run", accepted[0].detail)
        // Workout 5 is on day 7, not the day it was accepted for.
        assertTrue("Unavailable day — Moved since (lapsed" in accepted[1].detail, accepted[1].detail)
        assertTrue(report.passed)
        assertEquals(ALL_CHECKS, PlanVerifier.verify(input()).checks.map { it.name })
    }

    @Test
    fun `move AC 127 and 128 the long-run check is INFO with the reason only when every failing week has an accepted deviation`() {
        val weeks = workouts(listOf(7.0, 7.0, 5.0).withIndex().flatMap { (i, miles) -> trainingWeek(i, miles) })
        val longRuns = weeks.filter { it.day % 7 == 6 }
        val share = checkNotNull(Rule.R2.checkName)
        val acceptedFor = { w: PlanWorkout, label: String, day: Int ->
            AcceptedDeviation(w.id, dayOf(day), label, null, "Trail race week")
        }
        val failing = input(weeks).copy(futureEvents = null)
        val longRun = { deviations: List<AcceptedDeviation> ->
            PlanVerifier.verify(failing.copy(acceptedDeviations = deviations)).checks.single { it.name == CheckNames.LONG_RUN }
        }
        assertEquals(CheckStatus.FAIL, longRun(emptyList()).status)

        val waived = longRun(longRuns.take(2).map { acceptedFor(it, share, it.day) })
        assertEquals(CheckStatus.INFO, waived.status)
        assertTrue("Trail race week" in waived.detail, waived.detail)

        // Another week's, another rule's, or one whose workout has left its date waives nothing.
        val third = longRuns[2]
        for (none in listOf(
            listOf(acceptedFor(third, share, third.day)),
            longRuns.take(2).map { acceptedFor(it, "Limited day", it.day) },
            longRuns.take(2).map { acceptedFor(it, share, it.day - 1) },
        )) {
            assertEquals(CheckStatus.FAIL, longRun(none).status, "$none")
        }
    }

    @Test
    fun `move C COR-1 and COR-2 after a move or Accept, a deviation for the week the write made fail turns the long-run FAIL to INFO`() {
        // Long runs of 7 mi in weeks 0, 2 and 4 are over their share: weeks 0 and 2 are the method's two exceptions.
        val weeks = workouts(listOf(7.0, 5.0, 7.0, 5.0, 7.0).withIndex().flatMap { (i, miles) -> trainingWeek(i, miles) })
        val share = checkNotNull(Rule.R2.checkName)
        // Week i's easy runs are 4i+1 to 4i+3 on days 7i, 7i+1 and 7i+3, its long run 4i+4 on day 7i+6.
        val longOf = { week: Int -> 4L * week + 4 to dayOf(7 * week + 6) }
        // Accepted for the move of easy run 15 onto day 24, in week 3, after which week 4's long run 20 was over its share.
        val forMove = AcceptedDeviation(15, dayOf(24), share, dayOf(28), "Race-week shuffle", mapOf(longOf(4)))
        val scopes =
            listOf(
                VerificationScope.AfterMove(2, dayOf(24)..dayOf(24)),
                VerificationScope.AfterAccept(20, 2, start),
            )
        for (scope in scopes) {
            val written = input(weeks).copy(futureEvents = null, scope = scope)
            val longRun = { deviations: List<AcceptedDeviation> ->
                PlanVerifier.verify(written.copy(acceptedDeviations = deviations)).checks.single { it.name == CheckNames.LONG_RUN }
            }
            assertEquals(CheckStatus.FAIL, longRun(emptyList()).status, "$scope")

            val waived = longRun(listOf(forMove))
            assertEquals(CheckStatus.INFO, waived.status, "$scope")
            assertTrue("Race-week shuffle" in waived.detail, waived.detail)
            // On week 4's long run itself too.
            val (id, date) = longOf(4)
            assertEquals(CheckStatus.INFO, longRun(listOf(AcceptedDeviation(id, date, share, null, "Long day"))).status, "$scope")
            // Another rule's, or one whose target left its date, waives nothing.
            for (none in listOf(
                forMove.copy(label = "Limited day"),
                forMove.copy(
                    targets =
                        mapOf(
                            id to date.minusDays(1),
                        ),
                ),
            )) {
                assertEquals(CheckStatus.FAIL, longRun(listOf(none)).status, "$scope $none")
            }
        }
    }

    @Test
    fun `move AC 134 the calendar counts an event the record maps to a plan workout as the folder's`() {
        val unlinked = eventsFor(plan).map { if (it.planWorkoutId == 5L) it.copy(planFolderId = null, planWorkoutId = null) else it }

        assertEquals(CheckStatus.FAIL, check(input().copy(futureEvents = unlinked), CheckNames.CALENDAR).status)
        assertEquals(
            CheckStatus.PASS,
            check(input().copy(futureEvents = unlinked, movedEvents = mapOf(105L to 5L)), CheckNames.CALENDAR).status,
        )
    }

    /** Workout 2 moved from day 1 to day 2, read back as [events] say, with what was sent. */
    private fun moveInput(
        events: List<CalendarEvent> = eventsFor(movedTo(2, 2)),
        applied: Boolean = true,
        workouts: List<PlanWorkout> = movedTo(2, 2),
        movedEvents: Map<Long, Long> = emptyMap(),
    ): MoveVerificationInput {
        val workout = plan.single { it.id == 2L }
        return MoveVerificationInput(
            base =
                input(workouts).copy(
                    futureEvents = events,
                    appliedPlan = AppliedPlanRef(if (applied) FOLDER_ID else null, start),
                    scope = VerificationScope.AfterMove(0, dayOf(1)..dayOf(2)),
                ),
            expectedSlots = listOf(MoveExpectedSlot(2, 2, workout.name, workout.description)),
            expectedEvents = listOf(MoveExpectedEvent(102, 2, FOLDER_ID, 2, dayOf(2), workout.name, workout.description)),
            applied = applied,
            movedWorkoutIds = setOf(2),
            movedEvents = movedEvents,
        )
    }

    private fun MoveVerificationInput.statuses() = PlanVerifier.verifyMove(this).checks.associate { it.name to it.status }

    @Test
    fun `move AC 98 to 100 and 106 a move read back as written passes its own checks and the folder's`() {
        val report = PlanVerifier.verifyMove(moveInput())

        assertEquals(ALL_CHECKS + MOVE_CHECKS, report.checks.map { it.name })
        assertTrue(report.passed, "${report.failing}")
        assertEquals(
            listOf(CheckNames.TITLE, CheckNames.DURATION, CheckNames.PACE_TARGET),
            report.checks.filter { it.status == CheckStatus.SKIPPED }.map { it.name },
        )
    }

    @Test
    fun `move AC 104 an unapplied plan's event checks are SKIPPED with plan not applied`() {
        val checks = PlanVerifier.verifyMove(moveInput(events = emptyList(), applied = false)).checks.filter { it.name in MOVE_CHECKS }

        assertEquals(CheckStatus.PASS, checks.first().status)
        assertEquals(
            listOf(CheckNames.MOVE_EVENT, CheckNames.EVENT_LINK, CheckNames.DUPLICATE_EVENT).map {
                CheckResult(it, CheckStatus.SKIPPED, "plan not applied")
            },
            checks.drop(1),
        )
    }

    @Test
    fun `move AC 101 and 102 a dropped link is INFO matched by id, a link elsewhere FAILs, and a deviation waives neither`() {
        val moved = eventsFor(movedTo(2, 2))
        val dropped = moved.map { if (it.id == 102L) it.copy(planFolderId = null, planWorkoutId = null) else it }
        val elsewhere = moved.map { if (it.id == 102L) it.copy(planWorkoutId = 3) else it }

        val droppedReport = PlanVerifier.verifyMove(moveInput(dropped))
        val link = droppedReport.checks.single { it.name == CheckNames.EVENT_LINK }
        assertEquals(CheckResult(CheckNames.EVENT_LINK, CheckStatus.INFO, "plan link dropped; matched by event id"), link)
        assertTrue(droppedReport.passed, "${droppedReport.failing}")
        val deviation = AcceptedDeviation(2, dayOf(2), "Limited day", null, "Short lunch run")
        val relinked = moveInput(elsewhere).let { it.copy(base = it.base.copy(acceptedDeviations = listOf(deviation))) }
        assertEquals(CheckStatus.FAIL, relinked.statuses()[CheckNames.EVENT_LINK])
        val misplaced = moveInput(workouts = movedTo(2, 3)).let { it.copy(base = it.base.copy(acceptedDeviations = listOf(deviation))) }
        assertEquals(CheckStatus.FAIL, misplaced.statuses()[CheckNames.MOVE_WORKOUT])
    }

    @Test
    fun `move AC 103 two events of one plan workout FAIL duplicate-event, one found by its link and the map counts once`() {
        val moved = eventsFor(movedTo(2, 2))
        val second = CalendarEvent(900, CalendarEvent.WORKOUT, dayOf(2), "Again", null, null)

        assertEquals(CheckStatus.PASS, moveInput(moved, movedEvents = mapOf(102L to 2L)).statuses()[CheckNames.DUPLICATE_EVENT])
        val duplicate = PlanVerifier.verifyMove(moveInput(moved + second, movedEvents = mapOf(900L to 2L)))
        val check = duplicate.checks.single { it.name == CheckNames.DUPLICATE_EVENT }
        assertEquals(CheckStatus.FAIL, check.status)
        assertTrue("workout 2 has events 102, 900" in check.detail, check.detail)
    }

    @Test
    fun `move C COR-5 a check failing only on what failed before the move is INFO, one with a new problem still FAILs`() {
        val stale = CalendarEvent(900, CalendarEvent.WORKOUT, dayOf(2), "Old session", FOLDER_ID, 99)
        val moved = eventsFor(movedTo(2, 2))
        val before = { input: MoveVerificationInput ->
            input.copy(beforeWorkouts = plan, beforeEvents = eventsFor(plan) + stale)
        }

        val kept = PlanVerifier.verifyMove(before(moveInput(moved + stale)))
        val calendar = kept.checks.single { it.name == CheckNames.CALENDAR }
        assertEquals(CheckStatus.INFO, calendar.status)
        assertEquals("pre-existing: stale 'Old session' on ${dayOf(2)}", calendar.detail)
        assertTrue(kept.passed, "${kept.failing}")

        // The moved event read back elsewhere adds a problem the plan did not have before.
        val lost = moved.filter { it.id != 102L } + stale
        assertEquals(CheckStatus.FAIL, before(moveInput(lost)).statuses()[CheckNames.CALENDAR])
        // Without the plan as read before, nothing is held as pre-existing.
        assertEquals(CheckStatus.FAIL, moveInput(moved + stale).statuses()[CheckNames.CALENDAR])
    }

    @Test
    fun `move C RR-2 a problem the move caused stays FAIL though its text matches part of a pre-existing problem's name`() {
        val raceDate = dayOf(raceDay)
        // A name holding the detail's own separator: its text, split on "; ", ends as the new problem's text does.
        val old = plan.first().copy(id = 100, day = raceDay, name = "Old; missing 'Target' on $raceDate")
        val target = plan.first().copy(id = 101, day = raceDay, name = "Target' on $raceDate")
        val after = movedTo(2, 2) + old + target
        // Before the move only the old item's event was missing; after it, the target's is missing too.
        val input =
            moveInput(eventsFor(movedTo(2, 2)), workouts = after).let {
                it.copy(
                    base = it.base.copy(scope = VerificationScope.AfterMove(0, dayOf(1)..raceDate)),
                    beforeWorkouts = plan + old + target,
                    beforeEvents = eventsFor(plan + target),
                )
            }

        val calendar = PlanVerifier.verifyMove(input).checks.single { it.name == CheckNames.CALENDAR }
        assertEquals(CheckStatus.FAIL, calendar.status, calendar.detail)
        // The old item alone, missing before and after, is still held as pre-existing.
        val kept = input.copy(base = input.base.copy(futureEvents = eventsFor(movedTo(2, 2) + target)))
        assertEquals(CheckStatus.INFO, kept.statuses()[CheckNames.CALENDAR])
    }

    private companion object {
        const val VDOT = 50.0
        const val FOLDER_ID = 42L
        val ALL_CHECKS =
            listOf(
                "workout-count",
                "start-alignment",
                "id-order",
                "title",
                "duration",
                "pace-target",
                "long-run",
                "run-spikes",
                "race-date",
                "calendar",
            )
        val MOVE_CHECKS = listOf("move-workout", "move-event", "event-link", "duplicate-event")
    }
}
