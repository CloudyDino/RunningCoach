package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.DtoMapping
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.RaceDistanceChoiceRecord
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.GoalPrediction
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.ReadinessSignals
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.fullWeeks
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.ui.GeneratorTestbed.Companion.COACHED
import com.runningcoach.ui.GeneratorTestbed.Companion.OWNER
import com.runningcoach.ui.GeneratorTestbed.Companion.TIER_LONG_RUN_MILES
import com.runningcoach.ui.GeneratorTestbed.Companion.TIER_RUN_MILES
import com.runningcoach.ui.GeneratorTestbed.Companion.event
import io.ktor.http.HttpMethod
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A Race plan's goal-time prefill and the untouched state of every prefilled field, asserted on the holder (SPEC §5, §X). */
class GoalPrefillTest {
    @TempDir
    lateinit var dir: Path

    private val bed by lazy { GeneratorTestbed(dir) }

    /** The 25:00 5K this Monday, the testbed's anchor, and its VDOT. */
    private val anchorDate: LocalDate get() = mondayOnOrBefore(bed.today)

    private fun GeneratorState.vdot(): Double = AnchorSelector.anchorVdot(assertNotNull(selectedAnchor))

    /** The goal [state]'s inputs predict, as `m:ss` or `h:mm:ss`, with [weeksAway] full weeks away. */
    private fun predicted(
        state: GeneratorState,
        fullWeeks: Int?,
        weeksAway: Int = 0,
    ): String {
        val prediction = assertNotNull(GoalPrediction.predict(state.vdot(), state.raceDistanceM, fullWeeks))
        return formatDuration(GoalPrediction.withAway(prediction.timeSec, weeksAway).toLong())
    }

    private suspend fun TestScope.select(
        holder: GeneratorHolder,
        athleteId: String,
        session: AthleteSession,
    ): GeneratorState {
        session.select(athleteId)
        testScheduler.runCurrent()
        return holder.state.first { it.today != null && !it.loading }
    }

    @Test
    fun `AC 167 and 170 the goal is the anchor's prediction with the gain over the full weeks, marked prefilled`() =
        runTest {
            bed.athlete(OWNER, runMiles = TIER_RUN_MILES, longRunMiles = TIER_LONG_RUN_MILES)
            val (session, holder) = bed.holder(this)
            holder.load().join()

            val loaded = holder.state.value
            assertEquals(anchorDate.toKotlinLocalDate(), loaded.selectedAnchor?.date)
            assertEquals(predicted(loaded, null), loaded.goalTime, "no race date: no gain")
            assertTrue(Prefill.GOAL in loaded.prefilled)

            bed.fillRace(holder)
            val race = holder.state.value
            assertEquals(FULL_WEEKS, PlanRequestValidator.fullWeeks(bed.start, bed.raceDate))
            assertEquals(predicted(race, FULL_WEEKS), race.goalTime)
            assertTrue(Prefill.GOAL in race.prefilled)
            waitForPreview()
            val spec = assertNotNull(holder.state.value.preview).spec
            assertEquals(GoalPrediction.predict(race.vdot(), TEN_K_M, FULL_WEEKS)?.timeSec, spec.goalTimeSec)
            session.close()
        }

    @Test
    fun `AC 171 an untouched goal follows the distance, race date, start date and anchor`() =
        runTest {
            bed.athlete(OWNER, runMiles = TIER_RUN_MILES, longRunMiles = TIER_LONG_RUN_MILES)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder)

            holder.setRaceDistance(HALF_MARATHON_M)
            assertEquals(predicted(holder.state.value, FULL_WEEKS), holder.state.value.goalTime)
            holder.setRaceDate(bed.raceDate.plusWeeks(4).toKotlinLocalDate())
            assertEquals(predicted(holder.state.value, FULL_WEEKS + 4), holder.state.value.goalTime, "16 weeks: +2 VDOT")
            holder.setStartDate(bed.start.plusWeeks(5).toKotlinLocalDate())
            assertEquals(predicted(holder.state.value, FULL_WEEKS - 1), holder.state.value.goalTime, "11 weeks: +1 VDOT")
            holder.addManualRace(bed.today.minusDays(3).toKotlinLocalDate(), TEN_K_M, MANUAL_TEN_K_SEC).join()
            holder.selectAnchor(
                holder.state.value.candidates
                    .single { it.source == AnchorSource.MANUAL },
            )
            val manual = holder.state.value
            assertEquals(predicted(manual, FULL_WEEKS - 1), manual.goalTime)
            assertTrue(Prefill.GOAL in manual.prefilled)
            session.close()
        }

    @Test
    fun `AC 172 a typed goal stays through distance and date changes and reloads, not marked prefilled`() =
        runTest {
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder)

            holder.setGoalTime(TYPED)
            holder.setRaceDistance(MARATHON_M)
            holder.setRaceDate(bed.raceDate.plusWeeks(2).toKotlinLocalDate())
            holder.load().join()

            val state = holder.state.value
            assertEquals(TYPED, state.goalTime)
            assertFalse(Prefill.GOAL in state.prefilled)
            session.close()
        }

    @Test
    fun `AC 173 a cleared goal stays empty through changes and reloads, and the plan and its record carry no goal`() =
        runTest {
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder)

            holder.setGoalTime("")
            holder.setRaceDistance(HALF_MARATHON_M)
            holder.setStartDate(bed.start.plusDays(2).toKotlinLocalDate())
            holder.load().join()
            waitForPreview()

            val state = holder.state.value
            assertEquals("" to false, state.goalTime to (Prefill.GOAL in state.prefilled))
            val plan = assertNotNull(state.preview)
            assertNull(plan.spec.goalTimeSec)
            assertNull(DtoMapping.planRecord(plan, FOLDER_ID, OWNER, OWNER).goalTimeSec)
            session.close()
        }

    @Test
    fun `AC 174 and 175 without an anchor, or past the tables, the goal is blank, unmarked, and nothing throws`() =
        runTest {
            // No runs at all: with easy runs the paces would be estimated from them (QA-1).
            bed.athlete(OWNER, race = false, weeks = 0)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder)
            assertNull(holder.state.value.selectedAnchor)
            assertEquals("" to false, holder.state.value.goalTime to (Prefill.GOAL in holder.state.value.prefilled))

            // A 3:21 mile resolves at its own VDOT, but not 2 VDOT faster, over 16 weeks.
            holder.addManualRace(bed.today.minusDays(3).toKotlinLocalDate(), METERS_PER_MILE, FAST_MILE_SEC).join()
            holder.setRaceDistance(METERS_PER_MILE)
            holder.setRaceDate(bed.raceDate.plusWeeks(4).toKotlinLocalDate())
            val beyond = holder.state.value
            assertNotNull(GoalPrediction.predict(beyond.vdot(), METERS_PER_MILE, null), "the fixture resolves without a gain")
            assertEquals("" to false, beyond.goalTime to (Prefill.GOAL in beyond.prefilled))
            session.close()
        }

    @Test
    fun `QA-14 a goal left blank says why in a short line, and a typed or predicted one has none`() {
        val day = LocalDate.of(2027, 1, 4)
        val effort = AnchorCandidate(AnchorSource.RACE, day.minusDays(10).toKotlinLocalDate(), 5000.0, 1500.0, "a1")
        val form =
            GeneratorState(
                today = day.toKotlinLocalDate(),
                startDate = day.toKotlinLocalDate(),
                raceDate = day.plusWeeks(12).toKotlinLocalDate(),
                raceDistanceM = TEN_K_M,
                selectedAnchor = effort,
            )
        val ready = LoadedInputs(today = day.toKotlinLocalDate(), readiness = ReadinessSignals(60_000.0, 16_000.0, 5, 18_000.0, 12))
        val short = LoadedInputs(today = day.toKotlinLocalDate(), readiness = ReadinessSignals(8_000.0, 3_000.0, 2, 3_000.0, 3))

        assertNull(GeneratorDefaults.withGoal(form, ready, emptySet()).goalNote)
        assertEquals(GeneratorDefaults.GOAL_NEEDS_BASE, GeneratorDefaults.withGoal(form, short, emptySet()).goalNote)
        val estimated = form.copy(selectedAnchor = effort.copy(source = AnchorSource.EASY_RUNS, activityId = null))
        assertEquals(GeneratorDefaults.GOAL_NEEDS_EFFORT, GeneratorDefaults.withGoal(estimated, ready, emptySet()).goalNote)
        assertEquals(
            GeneratorDefaults.GOAL_NEEDS_EFFORT,
            GeneratorDefaults.withGoal(form.copy(selectedAnchor = null), ready, emptySet()).goalNote,
        )
        assertNull(GeneratorDefaults.withGoal(form.copy(goalTime = "45:00"), short, setOf(Prefill.GOAL)).goalNote)
    }

    @Test
    fun `AC 176 Base, Maintenance and Post-race plans send no goal`() =
        runTest {
            bed.athlete(OWNER, runMiles = TIER_RUN_MILES, longRunMiles = TIER_LONG_RUN_MILES)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder)
            assertTrue(
                holder.state.value.goalTime
                    .isNotEmpty(),
            )

            for (type in listOf(PlanType.BASE, PlanType.MAINTENANCE)) {
                holder.setPlanType(type)
                waitForPreview()
                assertNull(assertNotNull(holder.state.value.preview, "$type").spec.goalTimeSec, "$type")
            }
            holder.setPlanType(PlanType.POST_RACE)
            holder.setPostRaceDate(bed.today.minusDays(2).toKotlinLocalDate())
            waitForPreview()
            assertNull(assertNotNull(holder.state.value.preview, "${holder.state.value.validation}").spec.goalTimeSec)
            session.close()
        }

    @Test
    fun `AC 177 switching A to B to A restores A's typed goal and B's cleared one, and writes no goal to prefs`() =
        runTest {
            bed.athlete(OWNER, runMiles = TIER_RUN_MILES, longRunMiles = TIER_LONG_RUN_MILES)
            bed.athlete(COACHED, runMiles = TIER_RUN_MILES, longRunMiles = TIER_LONG_RUN_MILES)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            val prefs = {
                dir
                    .resolve("preferences.json")
                    .takeIf(Files::exists)
                    ?.let(Files::readAllBytes)
                    ?.toList()
            }
            val before = prefs()
            holder.setGoalTime(TYPED)

            val coached = select(holder, COACHED, session)
            assertTrue(Prefill.GOAL in coached.prefilled, "untouched, so prefilled")
            assertEquals(predicted(coached, null), coached.goalTime, "an athlete with no draft is prefilled")
            holder.setGoalTime("")

            val owner = select(holder, OWNER, session)
            assertEquals(TYPED to false, owner.goalTime to (Prefill.GOAL in owner.prefilled))
            val back = select(holder, COACHED, session)
            assertEquals("" to false, back.goalTime to (Prefill.GOAL in back.prefilled))
            testScheduler.runCurrent()
            assertEquals(before, prefs(), "the preferences file is as it was before the goals were typed")
            session.close()
        }

    /** Each prefilled field's value and whether it is marked prefilled, as the form holds them (SPEC AC 189). */
    private fun field(
        state: GeneratorState,
        field: Prefill,
    ): Pair<Any?, Boolean> =
        (field in state.prefilled).let { marked ->
            when (field) {
                Prefill.RUN_PATTERN -> listOf(state.runsPerWeek, state.unavailableDays, state.limitedWeekdays, state.longRunDay) to marked
                Prefill.PLAN_TYPE -> state.planType to marked
                Prefill.DOWN_WEEKS -> state.downWeekEvery to marked
                Prefill.RACE_DISTANCE -> state.raceDistanceM to marked
                Prefill.RACE_DATE -> state.raceDate to marked
                Prefill.NAME -> state.name to marked
                Prefill.GOAL -> state.goalTime to marked
                Prefill.STARTING_FITNESS -> state.startingFitness to marked
                Prefill.STARTING_FATIGUE -> state.startingFatigue to marked
            }
        }

    /**
     * Edits [field] to a value a reload would not prefill: Race picked by hand over the Post-race offer; the stored
     * distance choice then changed under the edit, so only the edit keeps the picked half; a blank name, which the
     * calendar race would fill.
     */
    private suspend fun edit(
        holder: GeneratorHolder,
        field: Prefill,
    ) {
        when (field) {
            Prefill.RUN_PATTERN -> holder.toggleUnavailableDay(DayOfWeek.MONDAY)
            Prefill.PLAN_TYPE -> holder.setPlanType(PlanType.RACE)
            Prefill.DOWN_WEEKS -> holder.setDownWeeks(DOWN_WEEKS)
            Prefill.RACE_DISTANCE -> {
                holder.setRaceDistance(HALF_MARATHON_M).join()
                bed.store.updateAthlete(OWNER) { it.copy(raceDistanceChoice = RaceDistanceChoiceRecord(MARATHON_M, CALENDAR_ID)) }
            }
            Prefill.RACE_DATE -> holder.setRaceDate(bed.raceDate.plusWeeks(1).toKotlinLocalDate())
            Prefill.NAME -> holder.setName("")
            Prefill.GOAL -> holder.setGoalTime(TYPED)
            Prefill.STARTING_FITNESS -> holder.setStartingFitness("72.5")
            Prefill.STARTING_FATIGUE -> holder.setStartingFatigue("81.5")
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Prefill::class)
    fun `AC 189 an edited field stays through a reload, and an athlete switch makes it untouched again but the goal`(field: Prefill) =
        runTest {
            val calendarRace =
                event(CALENDAR_ID, "RACE_A", bed.raceDate, name = "City 10K", extra = ""","type":"Run","distance":$TEN_K_M""")
            // For the plan type, the applied Race plan's race 6 days ago: Post-race recovery is offered (AC 129).
            val applied = APPLIED_ID.takeIf { field == Prefill.PLAN_TYPE }
            if (applied != null) {
                val race =
                    PlanRecord(applied, OWNER, OWNER, "DANIELS", raceDate = "${bed.today.minusDays(6)}", raceDistanceMeters = TEN_K_M)
                bed.store.save(AppPreferences(plans = mapOf("$applied" to race)))
            }
            bed.athlete(OWNER, events = "[$calendarRace]", appliedPlanId = applied)
            bed.athlete(COACHED)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            val prefilled = field(holder.state.value, field)

            edit(holder, field)
            val edited = field(holder.state.value, field)
            holder.load().join()

            assertNotEquals(prefilled.first, edited.first, "the edit differs from the prefill")
            assertEquals(edited.first to false, field(holder.state.value, field), "kept through the reload, not prefilled")
            select(holder, COACHED, session)
            val again = field(select(holder, OWNER, session), field)
            if (field == Prefill.GOAL) {
                assertEquals(edited, again, "the goal follows its draft (AC 177)")
            } else {
                // Untouched again: as a fresh session loads it from the same preferences.
                val (fresh, freshHolder) = bed.holder(this)
                freshHolder.load().join()
                assertEquals(field(freshHolder.state.value, field), again)
                assertNotEquals(edited.first, again.first)
                fresh.close()
            }
            session.close()
        }

    @Test
    fun `AC 189 loads and previews mark no field edited, store no choice, and the next load's calendar race moves the race fields`() =
        runTest {
            val first = event(CALENDAR_ID, "RACE_A", bed.raceDate, name = "City 10K", extra = ""","type":"Run","distance":$TEN_K_M""")
            val later = bed.raceDate.plusWeeks(2)
            val second =
                event(NEW_CALENDAR_ID, "RACE_A", later, name = "Lake half", extra = ""","type":"Run","distance":$HALF_MARATHON_M""")
            bed.athlete(OWNER, events = "[$first]")
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[$second]")
            val (session, holder) = bed.holder(this)

            holder.load().join()
            waitForPreview()
            testScheduler.runCurrent()
            assertNull(
                bed.store
                    .load()
                    .settings(OWNER)
                    .raceDistanceChoice,
                "a prefilled distance is no choice",
            )
            holder.load().join()

            val state = holder.state.value
            assertEquals(listOf(HALF_MARATHON_M, later.toKotlinLocalDate()), listOf(state.raceDistanceM, state.raceDate))
            assertEquals("City 10K", state.name, "a name is only filled while blank")
            session.close()
        }

    @Test
    fun `AC 191 a prefilled goal builds the same request, plan and record as the same goal typed`() =
        runTest {
            bed.athlete(OWNER, runMiles = TIER_RUN_MILES, longRunMiles = TIER_LONG_RUN_MILES)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder)
            waitForPreview()
            val prefilled = assertNotNull(holder.state.value.preview)

            holder.setGoalTime(holder.state.value.goalTime)
            waitForPreview()
            val typed = assertNotNull(holder.state.value.preview)

            assertEquals(prefilled.spec, typed.spec)
            assertEquals(DtoMapping.planRecord(prefilled, FOLDER_ID, OWNER, OWNER), DtoMapping.planRecord(typed, FOLDER_ID, OWNER, OWNER))
            session.close()
        }

    @Test
    fun `AC 217 a 14-day away stretch before race day slows the prefill 2 percent and says so`() =
        runTest {
            val away = bed.start.plusWeeks(3)
            bed.store.save(
                AppPreferences(
                    athletes =
                        mapOf(
                            OWNER to AthleteSettings(awayPeriods = listOf(AwayPeriodRecord("$away", "${away.plusDays(13)}"))),
                        ),
                ),
            )
            bed.athlete(OWNER, runMiles = TIER_RUN_MILES, longRunMiles = TIER_LONG_RUN_MILES)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder)

            val state = holder.state.value
            assertEquals(predicted(state, FULL_WEEKS, weeksAway = 2), state.goalTime)
            assertTrue(Prefill.GOAL in state.prefilled)
            session.close()
        }

    private companion object {
        const val FULL_WEEKS = 12
        const val TYPED = "45:00"
        const val MANUAL_TEN_K_SEC = 2400.0
        const val FAST_MILE_SEC = 201.0
        const val FOLDER_ID = 900L
        const val CALENDAR_ID = 101L
        const val DOWN_WEEKS = 5
        const val NEW_CALENDAR_ID = 202L
        const val APPLIED_ID = 700L
    }
}
