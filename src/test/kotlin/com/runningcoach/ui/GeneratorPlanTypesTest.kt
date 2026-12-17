package com.runningcoach.ui

import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.Availability
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.DayAvailability
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.GoalPrediction
import com.runningcoach.domain.GradedReturn
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanGoal
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.fullWeeks
import com.runningcoach.testing.respondJson
import com.runningcoach.ui.GeneratorTestbed.Companion.COACHED
import com.runningcoach.ui.GeneratorTestbed.Companion.OWNER
import com.runningcoach.ui.GeneratorTestbed.Companion.TIER_LONG_RUN_MILES
import com.runningcoach.ui.GeneratorTestbed.Companion.TIER_RUN_MILES
import com.runningcoach.ui.GeneratorTestbed.Companion.event
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DayOfWeek.THURSDAY
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.LocalDate
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** Runs each dispatched coroutine at once on the dispatching thread. */
private object DirectDispatcher : CoroutineDispatcher() {
    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) = block.run()
}

/** The plan builder's plan types, Down weeks select, availability input and notes, asserted on the holder (SPEC §3, §1). */
class GeneratorPlanTypesTest {
    @TempDir
    lateinit var dir: Path

    private val bed by lazy { GeneratorTestbed(dir) }

    private fun dates(
        first: LocalDate,
        last: LocalDate,
        day: DayAvailability,
    ): Map<LocalDate, DayAvailability> = generateSequence(first) { it.plusDays(1) }.takeWhile { it <= last }.associateWith { day }

    private fun awayPeriods(vararg periods: AwayPeriodRecord) =
        bed.store.save(AppPreferences(athletes = mapOf(OWNER to AthleteSettings(awayPeriods = periods.toList()))))

    @Test
    fun `the Down weeks select names each interval by its down week's place, the stored N unchanged (user, 2026-12-05)`() {
        assertEquals(
            listOf("Every 4th week", "Every 5th week", "Every 6th week", "Off"),
            (PlanRequestValidator.DOWN_WEEK_INTERVALS.sorted() + null).map(::downWeeksLabel),
        )
        assertEquals(setOf(3, 4, 5), PlanRequestValidator.DOWN_WEEK_INTERVALS)
    }

    @Test
    fun `AC 24 the request holds every plan date's resolved availability from prefs and future events, and earlier stretches`() =
        runTest {
            val away = bed.start.plusWeeks(3)
            val sick = bed.start.plusWeeks(6)
            // Ten days away up to the day before the start: its return window reaches into the plan.
            val earlier = DateStretch(bed.start.minusDays(10), bed.start.minusDays(1))
            awayPeriods(
                AwayPeriodRecord("$away", "${away.plusDays(2)}"),
                AwayPeriodRecord("${earlier.first}", "${earlier.last}"),
            )
            val events = "[${event(1, "SICK", sick, sick.plusDays(1), availability = "LIMITED", capSec = CAP_SEC)}]"
            bed.athlete(OWNER, events = events)
            val (session, holder) = bed.holder(this)

            holder.load().join()
            bed.fillRace(holder)
            waitForPreview()

            val availability = assertNotNull(holder.state.value.preview, "${holder.state.value.fieldErrors}").spec.availability
            assertEquals(
                dates(away, away.plusDays(2), DayAvailability(Availability.UNAVAILABLE)) +
                    dates(sick, sick.plusDays(1), DayAvailability(Availability.LIMITED, CAP_SEC)),
                availability.days.mapKeys { it.key.toJavaLocalDate() },
            )
            assertEquals(listOf(earlier), availability.earlierStretches)
            assertNull(holder.state.value.calendarNote)
            session.close()
        }

    @Test
    fun `AC 24 and 30 a sick period over the start date is one 14-day stretch, returning in halves, and moves the goal 2 weeks`() =
        runTest {
            // Sick 1-14 Mar 2027, the plan starting on Wednesday 10 Mar: one layoff of 14 days, not 9 days and 5.
            val sick = DateStretch(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 14))
            val start = LocalDate.of(2027, 3, 10)
            awayPeriods(AwayPeriodRecord("${sick.first}", "${sick.last}"))
            // Running at the 10K's performance tier, so the goal prefills.
            bed.athlete(OWNER, runMiles = TIER_RUN_MILES, longRunMiles = TIER_LONG_RUN_MILES)
            val (session, holder) = bed.holder(this)

            holder.load().join()
            holder.setStartDate(start.toKotlinLocalDate())
            bed.fillRace(holder)
            waitForPreview()

            val state = holder.state.value
            val plan = assertNotNull(state.preview, "${state.fieldErrors}")
            assertEquals(listOf(sick), plan.spec.availability.awayStretches())
            assertEquals(listOf(sick), plan.intent.awayStretches)
            val window = plan.intent.returnWindows(plan.spec.startDate).single()
            val shares = (15..29).associate { it to GradedReturn.share(window, kotlinx.datetime.LocalDate(2027, 3, it)) }
            assertEquals((15..21).associateWith { 0.5 } + (22..28).associateWith { 0.75 } + mapOf(29 to null), shares)
            // The goal moves by the stretch's 2 full weeks (AC 217).
            val vdot = AnchorSelector.anchorVdot(assertNotNull(state.selectedAnchor))
            val predicted = assertNotNull(GoalPrediction.predict(vdot, TEN_K_M, PlanRequestValidator.fullWeeks(start, bed.raceDate)))
            assertEquals(formatDuration(GoalPrediction.withAway(predicted.timeSec, 2).toLong()), state.goalTime)
            assertTrue(Prefill.GOAL in state.prefilled)
            session.close()
        }

    @Test
    fun `AC 24 a start and race past the calendar read so far read it again through race day, holiday and race-day note included`() =
        runTest {
            // Today Wed 3 Mar 2027: a load reads events through the default start's 31st week, Mon 11 Oct. A plan from
            // 5 Apr to a race on Sat 23 Oct runs past that, into a holiday over race day.
            val start = LocalDate.of(2027, 4, 5)
            val race = LocalDate.of(2027, 10, 23)
            val trip = event(9, "HOLIDAY", race.minusDays(1), race.plusDays(1), name = "Autumn trip")
            bed.athlete(OWNER, events = "[$trip]")
            val (session, holder) = bed.holder(this)
            holder.load().join()
            val events = {
                bed.server.requests.filter {
                    it.path == "/athlete/$OWNER/events" && it.query["category"] == null
                }
            }
            assertEquals(listOf("2027-10-11"), events().map { it.query["newest"] })
            assertNull(holder.state.value.raceDayNote)

            holder.setStartDate(start.toKotlinLocalDate())
            bed.fillRace(holder)
            holder.setRaceDate(race.toKotlinLocalDate())
            val state = holder.reloaded()

            assertEquals("$race", events().last().query["newest"], "read again through race day")
            assertEquals("Race day is inside Autumn trip (22 Oct – 24 Oct); the race stays on race day.", state.raceDayNote)
            waitForPreview()
            val plan = assertNotNull(holder.state.value.preview, "${holder.state.value.fieldErrors}")
            assertEquals(
                dates(race.minusDays(1), race.plusDays(1), DayAvailability(Availability.UNAVAILABLE)).filterKeys { it <= race },
                plan.spec.availability.days
                    .mapKeys { it.key.toJavaLocalDate() },
            )
            // A plan inside the read window starts no load.
            holder.setRaceDate(race.minusWeeks(2).toKotlinLocalDate())
            testScheduler.runCurrent()
            assertFalse(holder.state.value.loading)
            session.close()
        }

    @Test
    fun `AC 24 the read a load starts again through race day keeps loading shown until it lands, whatever the dispatcher`() =
        runTest {
            val race = LocalDate.of(2027, 10, 23)
            // The first calendar read waits until the race moves past it; the read again waits until the test looks.
            val first = CompletableDeferred<Unit>()
            val firstReached = CompletableDeferred<Unit>()
            val again = CompletableDeferred<Unit>()
            val reached = CompletableDeferred<Unit>()
            bed.server.on(HttpMethod.Get, "/athlete/$OWNER/events") { request ->
                if (request.url.parameters["category"] != null) {
                    respondJson("[]")
                } else {
                    firstReached.complete(Unit)
                    first.await()
                    respondJson("[]")
                }
            }
            bed.server.on(HttpMethod.Get, "/athlete/$OWNER/events") { request ->
                if (request.url.parameters["category"] != null) {
                    respondJson("[]")
                } else {
                    reached.complete(Unit)
                    again.await()
                    respondJson("[]")
                }
            }
            bed.athlete(OWNER, skipEvents = true)
            // The holder's loads run where they are dispatched, at once: a load launched from inside another then starts
            // before that one finishes, as on a multi-threaded dispatcher.
            val direct = CoroutineScope(backgroundScope.coroutineContext + DirectDispatcher)
            val (session, holder) = bed.holder(this, holderScope = direct)

            val load = holder.load()
            firstReached.await()
            holder.setStartDate(LocalDate.of(2027, 4, 5).toKotlinLocalDate())
            bed.fillRace(holder)
            holder.setRaceDate(race.toKotlinLocalDate())
            first.complete(Unit)
            load.join()
            reached.await()

            assertTrue(holder.state.value.loading, "the read again through $race is in flight")
            again.complete(Unit)
            holder.reloaded()
            assertFalse(holder.state.value.loading)
            session.close()
        }

    @Test
    fun `AC 24 a period after race day, an earlier stretch whose window is over and a 2-day one are left out, until the race moves`() =
        runTest {
            val afterRace = bed.raceDate.plusDays(1)
            // Four days ending 10 days before the start: their 4-day window ends 6 days before it.
            val over = DateStretch(bed.start.minusDays(13), bed.start.minusDays(10))
            // Two days ending the day before the start: too short for a return window.
            val short = DateStretch(bed.start.minusDays(2), bed.start.minusDays(1))
            awayPeriods(
                AwayPeriodRecord("$afterRace", "$afterRace"),
                AwayPeriodRecord("${over.first}", "${over.last}"),
                AwayPeriodRecord("${short.first}", "${short.last}"),
            )
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder)
            waitForPreview()

            val availability = assertNotNull(holder.state.value.preview, "${holder.state.value.fieldErrors}").spec.availability
            assertEquals(emptyMap(), availability.days)
            assertEquals(emptyList(), availability.earlierStretches)

            holder.setRaceDate(bed.raceDate.plusWeeks(1).toKotlinLocalDate())
            waitForPreview()
            val moved = assertNotNull(holder.state.value.preview, "${holder.state.value.fieldErrors}").spec.availability
            assertEquals(
                mapOf(afterRace to DayAvailability(Availability.UNAVAILABLE)),
                moved.days.mapKeys {
                    it.key.toJavaLocalDate()
                },
                "inside the longer plan",
            )
            session.close()
        }

    @Test
    fun `AC 24 unreadable calendar events leave the prefs periods alone, with the calendar note`() =
        runTest {
            val away = bed.start.plusWeeks(3)
            awayPeriods(AwayPeriodRecord("$away", "$away"))
            bed.athlete(OWNER, events = null)
            val (session, holder) = bed.holder(this)

            holder.load().join()
            bed.fillRace(holder)
            waitForPreview()

            val preview = assertNotNull(holder.state.value.preview)
            assertEquals(
                mapOf(away to DayAvailability(Availability.UNAVAILABLE)),
                preview.spec.availability.days
                    .mapKeys { it.key.toJavaLocalDate() },
            )
            assertEquals(SharedGeneratorHolder.CALENDAR_UNREAD_NOTE, holder.state.value.calendarNote)
            session.close()
        }

    @Test
    fun `AC 26 a prefs away period over race day validates, keeps the race and notes it without blocking Create`() =
        runTest {
            awayPeriods(AwayPeriodRecord("${bed.raceDate.minusDays(2)}", "${bed.raceDate.plusDays(1)}"))
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)

            holder.load().join()
            bed.fillRace(holder)
            waitForPreview()

            val state = holder.state.value
            val plan = assertNotNull(state.preview, "${state.validation}")
            assertEquals(
                bed.raceDate,
                plan.workouts
                    .single { it.kind == WorkoutKind.RACE }
                    .date
                    .toJavaLocalDate(),
            )
            assertTrue(
                plan.workouts.none {
                    it.date.toJavaLocalDate() in bed.raceDate.minusDays(2)..bed.raceDate.plusDays(1) &&
                        it.kind != WorkoutKind.RACE
                },
            )
            assertEquals("Race day is inside your away period (27 May – 30 May); the race stays on race day.", state.raceDayNote)
            assertEquals(emptyMap(), state.fieldErrors)
            assertTrue(state.canWrite)
            session.close()
        }

    @Test
    fun `AC 27 and 211 a HOLIDAY event without availability over race day is named in the note, with Create enabled`() =
        runTest {
            val trip = event(7, "HOLIDAY", bed.raceDate.minusDays(1), bed.raceDate.plusDays(1), name = "Race trip")
            bed.athlete(OWNER, events = "[$trip]")
            val (session, holder) = bed.holder(this)

            holder.load().join()
            bed.fillRace(holder)
            waitForPreview()

            val state = holder.state.value
            val plan = assertNotNull(state.preview, "${state.validation}")
            assertEquals(
                bed.raceDate,
                plan.workouts
                    .single { it.kind == WorkoutKind.RACE }
                    .date
                    .toJavaLocalDate(),
            )
            assertEquals("Race day is inside Race trip (28 May – 30 May); the race stays on race day.", state.raceDayNote)
            assertTrue(state.canWrite)
            // Base and Maintenance plans have no race day to note.
            holder.setPlanType(PlanType.BASE)
            assertNull(holder.state.value.raceDayNote)
            session.close()
        }

    @Test
    fun `AC 84 and 85 Down weeks default Off, follow method switches until picked, and reset with the athlete`() =
        runTest {
            bed.athlete(OWNER)
            bed.athlete(COACHED)
            val (session, holder) = bed.holder(this)
            holder.load().join()

            assertNull(holder.state.value.downWeekEvery)
            holder.setMethod(MethodId.SINGLES)
            assertNull(holder.state.value.downWeekEvery)
            holder.setDownWeeks(PICKED_DOWN)
            holder.setMethod(MethodId.DANIELS)
            assertEquals(PICKED_DOWN, holder.state.value.downWeekEvery)
            holder.load().join()
            assertEquals(PICKED_DOWN, holder.state.value.downWeekEvery)
            bed.fillRace(holder)
            waitForPreview()
            assertEquals(PICKED_DOWN, assertNotNull(holder.state.value.preview).spec.downWeekEvery)
            // Off goes to the request as null; Maintenance sends none but keeps the pick for Race and Base.
            holder.setDownWeeks(null)
            waitForPreview()
            assertNull(assertNotNull(holder.state.value.preview).spec.downWeekEvery)
            holder.setDownWeeks(PICKED_DOWN)
            holder.setPlanType(PlanType.MAINTENANCE)
            waitForPreview()
            assertNull(assertNotNull(holder.state.value.preview, "${holder.state.value.validation}").spec.downWeekEvery)
            holder.setPlanType(PlanType.BASE)
            waitForPreview()
            assertEquals(PICKED_DOWN, assertNotNull(holder.state.value.preview).spec.downWeekEvery)

            session.select(COACHED)
            testScheduler.runCurrent()
            val coached = holder.state.first { it.today != null && !it.loading }
            assertNull(coached.downWeekEvery)
            holder.setMethod(MethodId.SINGLES)
            assertNull(holder.state.value.downWeekEvery)
            session.close()
        }

    @Test
    fun `COR-5 a huge Base weeks value or a far race date gives its range error at once, walking no plan dates`() =
        runTest {
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder)
            holder.setPlanType(PlanType.BASE)

            for (text in listOf("2000000000", "99999999999999")) {
                val took = measureTime { holder.setBaseWeeks(text) }
                waitForPreview()
                assertTrue(took < 1.seconds, "$text took $took")
                assertEquals(PlanRequestValidator.BASE_WEEKS_MESSAGE, holder.state.value.fieldErrors[PlanRequestValidator.FIELD_WEEKS])
                assertNull(holder.state.value.preview)
            }
            holder.setBaseWeeks("")
            holder.setPlanType(PlanType.RACE)
            val far = LocalDate.of(9999, 12, 25)
            val took = measureTime { holder.setRaceDate(far.toKotlinLocalDate()) }
            waitForPreview()
            assertTrue(took < 1.seconds, "a race date in $far took $took")
            assertNotNull(holder.state.value.fieldErrors[PlanRequestValidator.FIELD_RACE_DATE])
            session.close()
        }

    @Test
    fun `AC 104 to 109 the four plan types build their own goals and switching keeps every other field`() =
        runTest {
            // Thursday limited, with no cap, in the athlete's intervals.icu weekdays.
            bed.athlete(
                OWNER,
                profile = """{"id":"$OWNER","training_availability":[{"day_of_week":4,"training_availability":"LIMITED"}]}""",
            )
            val (session, holder) = bed.holder(this)
            holder.load().join()
            assertEquals(listOf("Race", "Base building", "Maintenance", "Post-race recovery"), PlanType.entries.map { it.displayName })
            assertEquals(PlanType.RACE, holder.state.value.planType)
            bed.fillRace(holder)
            holder.setRunsPerWeek(RUNS)
            holder.setCurrentVolumeIn(CURRENT_MILES, METERS_PER_MILE)
            holder.setGoalTime(TYPED_GOAL)
            val kept = holder.state.value
            assertEquals(mapOf(THURSDAY to null), kept.limitedWeekdays)

            holder.setPlanType(PlanType.BASE)
            waitForPreview()
            val base = assertNotNull(holder.state.value.preview, "${holder.state.value.fieldErrors}").spec
            assertEquals(PlanGoal.Base(PlanRequestValidator.DEFAULT_BASE_WEEKS), base.goal)
            assertEquals(
                mapOf(kotlinx.datetime.DayOfWeek.THURSDAY to null),
                base.limitedWeekdays,
                "the Base plan keeps the limited Thursday",
            )
            holder.setBaseWeeks("12")
            waitForPreview()
            assertEquals(PlanGoal.Base(BASE_WEEKS), assertNotNull(holder.state.value.preview).spec.goal)
            holder.setBaseWeeks("31")
            waitForPreview()
            assertEquals("Choose 6 to 30 weeks.", holder.state.value.fieldErrors[PlanRequestValidator.FIELD_WEEKS])
            holder.setBaseWeeks("ten")
            waitForPreview()
            assertEquals("Enter the weeks as a whole number.", holder.state.value.fieldErrors[PlanRequestValidator.FIELD_WEEKS])
            assertEquals("Target weekly volume", ceilingLabel(PlanType.BASE))

            holder.setPlanType(PlanType.MAINTENANCE)
            waitForPreview()
            assertEquals(PlanGoal.Maintenance, assertNotNull(holder.state.value.preview).spec.goal)

            holder.setPlanType(PlanType.POST_RACE)
            waitForPreview()
            // QA-16: the race day defaults to the athlete's race on record, so it needs no entry.
            assertNotNull(holder.state.value.postRaceDate)
            assertNull(holder.state.value.fieldErrors[PlanRequestValidator.FIELD_RACE_DAY])
            assertNull(ceilingLabel(PlanType.POST_RACE))

            holder.setPlanType(PlanType.RACE)
            waitForPreview()
            val back = holder.state.value
            assertEquals(PlanGoal.Race(bed.raceDate.toKotlinLocalDate(), TEN_K_M), assertNotNull(back.preview).spec.goal)
            val fields = { s: GeneratorState ->
                listOf(
                    s.name,
                    s.method,
                    s.startDate,
                    s.runsPerWeek,
                    s.unavailableDays,
                    s.limitedWeekdays,
                    s.longRunDay,
                    s.ceiling,
                    s.currentVolume,
                    s.selectedAnchor,
                    s.raceDistanceM,
                    s.raceDate,
                    s.goalTime,
                )
            }
            assertEquals(fields(kept), fields(back))
            assertEquals(TYPED_GOAL to false, back.goalTime to (Prefill.GOAL in back.prefilled), "the typed goal, not a prediction")
            assertEquals(CURRENT_MILES, back.currentVolume.typed?.text)
            session.close()
        }

    @Test
    fun `AC 108 and 110 a Post-race race day starts the plan the next day or tomorrow, and a start past recovery is an error`() =
        runTest {
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            holder.setName("Recovery")
            holder.setPlanType(PlanType.POST_RACE)
            holder.setPostRaceDistance(TEN_K_M)

            holder.setPostRaceDate(bed.today.minusDays(2).toKotlinLocalDate())
            waitForPreview()
            val recovery = assertNotNull(holder.state.value.preview, "${holder.state.value.validation}")
            assertEquals(bed.today.plusDays(1), recovery.spec.startDate.toJavaLocalDate())
            assertIs<PlanGoal.PostRace>(recovery.spec.goal)

            // Ten days after a 10K, whose recovery is 7 days, recovery is over.
            holder.setPostRaceDate(bed.today.minusDays(TOO_LATE_DAYS).toKotlinLocalDate())
            waitForPreview()
            assertEquals(PlanRequestValidator.RECOVERY_OVER_MESSAGE, holder.state.value.fieldErrors[PlanRequestValidator.FIELD_START_DATE])
            session.close()
        }

    private fun appliedRecord(
        planType: PlanType,
        raceDate: LocalDate,
        distanceM: Double?,
        postRaceVolume: Double? = null,
        method: MethodId = MethodId.DANIELS,
        settings: AthleteSettings? = null,
    ) = bed.store.save(
        AppPreferences(
            athletes = settings?.let { mapOf(OWNER to it) }.orEmpty(),
            plans =
                mapOf(
                    "$APPLIED_ID" to
                        PlanRecord(
                            APPLIED_ID,
                            OWNER,
                            OWNER,
                            method.name,
                            raceDate = "$raceDate",
                            raceDistanceMeters = distanceM,
                            requestedStartDate = "${raceDate.minusWeeks(RACE_PLAN_WEEKS)}",
                            planType = planType.name,
                            postRaceVolume = postRaceVolume,
                        ),
                ),
        ),
    )

    @Test
    fun `AC 129 a 10K 6 days ago preselects Post-race recovery with its race, and 7 days ago does not`() =
        runTest {
            appliedRecord(PlanType.RACE, bed.today.minusDays(OFFER_DAYS), TEN_K_M)
            bed.athlete(OWNER, appliedPlanId = APPLIED_ID)
            val (session, holder) = bed.holder(this)

            holder.load().join()

            val offered = holder.state.value
            assertEquals(PlanType.POST_RACE, offered.planType)
            assertEquals(bed.today.minusDays(OFFER_DAYS).toKotlinLocalDate() to TEN_K_M, offered.postRaceDate to offered.postRaceDistanceM)
            assertTrue(Prefill.PLAN_TYPE in offered.prefilled)
            assertEquals(bed.today.plusDays(1).toKotlinLocalDate(), offered.startDate)
            waitForPreview()
            assertIs<PlanGoal.PostRace>(assertNotNull(holder.state.value.preview, "${holder.state.value.validation}").spec.goal)

            appliedRecord(PlanType.RACE, bed.today.minusDays(OFFER_DAYS + 1L), TEN_K_M)
            val (later, laterHolder) = bed.holder(this)
            laterHolder.load().join()
            assertEquals(PlanType.RACE, laterHolder.state.value.planType)
            later.close()
            session.close()
        }

    @Test
    fun `AC 129 a passed race without a distance recovers as a 5K, and a plan type picked first stays through reloads`() =
        runTest {
            appliedRecord(PlanType.RACE, bed.today.minusDays(OFFER_DAYS), null)
            bed.athlete(OWNER, appliedPlanId = APPLIED_ID)
            val (session, holder) = bed.holder(this)

            holder.load().join()
            assertEquals(PlanType.POST_RACE to FIVE_K_M, holder.state.value.planType to holder.state.value.postRaceDistanceM)

            holder.setPlanType(PlanType.MAINTENANCE)
            holder.load().join()
            assertEquals(PlanType.MAINTENANCE, holder.state.value.planType)
            session.close()
        }

    @Test
    fun `AC 130 an ending recovery offers Maintenance from after it, or Base building to its V_race`() =
        runTest {
            // A 10K 10 days ago: its recovery ended 3 days ago, so the next plan starts tomorrow.
            appliedRecord(PlanType.POST_RACE, bed.today.minusDays(TOO_LATE_DAYS), TEN_K_M, postRaceVolume = V_RACE_M)
            bed.athlete(OWNER, appliedPlanId = APPLIED_ID)
            val (session, holder) = bed.holder(this)
            holder.load().join()

            val notice = assertNotNull(holder.state.value.handOff)
            assertEquals(
                HandOffNotice(
                    bed.today.minusDays(3).toKotlinLocalDate(),
                    bed.today.plusDays(1).toKotlinLocalDate(),
                    V_RACE_M,
                    MethodId.DANIELS,
                ),
                notice,
            )
            holder.handOff(PlanType.MAINTENANCE).join()
            assertEquals(
                PlanType.MAINTENANCE to bed.today.plusDays(1).toKotlinLocalDate(),
                holder.state.value.planType to holder.state.value.startDate,
            )
            assertNull(holder.state.value.handOff)

            val (base, baseHolder) = bed.holder(this)
            baseHolder.load().join()
            baseHolder.handOff(PlanType.BASE)
            val handed = baseHolder.state.value
            assertEquals(PlanType.BASE to bed.today.plusDays(1).toKotlinLocalDate(), handed.planType to handed.startDate)
            assertEquals(V_RACE_M, handed.ceiling.number)
            base.close()

            // A recovery that ended 8 days ago offers nothing.
            appliedRecord(PlanType.POST_RACE, bed.today.minusDays(TOO_LATE_DAYS + 5L), TEN_K_M, postRaceVolume = V_RACE_M)
            val (stale, staleHolder) = bed.holder(this)
            staleHolder.load().join()
            assertNull(staleHolder.state.value.handOff)
            stale.close()
            session.close()
        }

    @Test
    fun `AC 130 a Singles recovery hands off in Singles, its V_race read in minutes, and a plan type picked first gets no hand-off`() =
        runTest {
            appliedRecord(
                PlanType.POST_RACE,
                bed.today.minusDays(TOO_LATE_DAYS),
                TEN_K_M,
                postRaceVolume = V_RACE_SEC,
                method = MethodId.SINGLES,
            )
            bed.athlete(OWNER, appliedPlanId = APPLIED_ID)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            assertEquals(MethodId.DANIELS, holder.state.value.method)

            holder.handOff(PlanType.BASE).join()

            val handed = holder.state.value
            assertEquals(
                listOf(PlanType.BASE, MethodId.SINGLES, bed.today.plusDays(1).toKotlinLocalDate()),
                listOf(handed.planType, handed.method, handed.startDate),
            )
            assertEquals(V_RACE_SEC, handed.ceiling.number, "seconds, in the Singles unit")
            session.close()

            val (picked, pickedHolder) = bed.holder(this)
            pickedHolder.setPlanType(PlanType.MAINTENANCE)
            pickedHolder.load().join()
            assertEquals(PlanType.MAINTENANCE to null, pickedHolder.state.value.let { it.planType to it.handOff })
            picked.close()
        }

    @Test
    fun `AC 130 and 82 Base building's V_race target stays a session draft, never saved over the athlete's stored ceiling`() =
        runTest {
            val stored = AthleteSettings(volumeCeilingMeters = STORED_CEILING_M)
            appliedRecord(PlanType.POST_RACE, bed.today.minusDays(TOO_LATE_DAYS), TEN_K_M, postRaceVolume = V_RACE_M, settings = stored)
            bed.athlete(OWNER, appliedPlanId = APPLIED_ID)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            assertEquals(STORED_CEILING_M, holder.state.value.ceiling.number)

            holder.handOff(PlanType.BASE).join()
            // Past the wait a typed ceiling is saved after.
            delay(SharedGeneratorHolder.CEILING_SAVE_DELAY_MS * 2)

            assertEquals(V_RACE_M, holder.state.value.ceiling.number)
            assertEquals(
                STORED_CEILING_M,
                bed.store
                    .load()
                    .settings(OWNER)
                    .volumeCeilingMeters,
            )
            // This session keeps the target through a reload and, as AC 109 keeps the ceiling text, on switching to Race.
            holder.load().join()
            holder.setPlanType(PlanType.RACE)
            assertEquals(V_RACE_M, holder.state.value.ceiling.number)
            val (next, nextHolder) = bed.holder(this)
            nextHolder.load().join()
            assertEquals(STORED_CEILING_M, nextHolder.state.value.ceiling.number, "the next session opens with the stored ceiling")
            next.close()
            session.close()
        }

    private companion object {
        const val STORED_CEILING_M = 96_000.0
        const val V_RACE_SEC = 9000.0
        const val CURRENT_MILES = "25"
        const val TYPED_GOAL = "45:00"
        const val CAP_SEC = 1800
        const val PICKED_DOWN = 5
        const val RUNS = 4
        const val BASE_WEEKS = 12
        const val APPLIED_ID = 700L
        const val RACE_PLAN_WEEKS = 12L
        const val OFFER_DAYS = 6L
        const val TOO_LATE_DAYS = 10L
        const val V_RACE_M = 40_000.0
    }
}
