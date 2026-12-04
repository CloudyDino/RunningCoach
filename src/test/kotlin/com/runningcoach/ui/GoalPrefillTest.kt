package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.DtoMapping
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.RaceDistanceChoiceRecord
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.GoalPrediction
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.ui.GeneratorTestbed.Companion.COACHED
import com.runningcoach.ui.GeneratorTestbed.Companion.OWNER
import com.runningcoach.ui.GeneratorTestbed.Companion.RACE_NAME
import com.runningcoach.ui.GeneratorTestbed.Companion.event
import io.ktor.http.HttpMethod
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Files
import java.nio.file.Path
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.test.assertEquals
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

    private fun help(state: GeneratorState): String = "Predicted from VDOT ${formatOneDecimal(state.vdot())} ($RACE_NAME, 1 Mar)"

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
    fun `AC 167 and 170 the goal is the anchor's prediction with the gain over the full weeks, and the help says so`() =
        runTest {
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()

            val loaded = holder.state.value
            assertEquals(anchorDate, loaded.selectedAnchor?.date)
            assertEquals(predicted(loaded, null), loaded.goalTime, "no race date: no gain")
            assertEquals(help(loaded), loaded.prefillHelp[Prefill.GOAL])

            bed.fillRace(holder)
            val race = holder.state.value
            assertEquals(FULL_WEEKS, PlanRequestValidator.fullWeeks(bed.start, bed.raceDate))
            assertEquals(predicted(race, FULL_WEEKS), race.goalTime)
            assertEquals("${help(race)} + expected gain over 12 weeks (+1 VDOT)", race.prefillHelp[Prefill.GOAL])
            holder.previewNow().join()
            val spec = assertNotNull(holder.state.value.preview).spec
            assertEquals(GoalPrediction.predict(race.vdot(), TEN_K_M, FULL_WEEKS)?.timeSec, spec.goalTimeSec)
            session.close()
        }

    @Test
    fun `AC 171 an untouched goal follows the distance, race date, start date and anchor`() =
        runTest {
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder)

            holder.setRaceDistance(HALF_MARATHON_M)
            assertEquals(predicted(holder.state.value, FULL_WEEKS), holder.state.value.goalTime)
            holder.setRaceDate(bed.raceDate.plusWeeks(4))
            assertEquals(predicted(holder.state.value, FULL_WEEKS + 4), holder.state.value.goalTime, "16 weeks: +2 VDOT")
            holder.setStartDate(bed.start.plusWeeks(5))
            assertEquals(predicted(holder.state.value, FULL_WEEKS - 1), holder.state.value.goalTime, "11 weeks: +1 VDOT")
            holder.addManualRace(bed.today.minusDays(3), TEN_K_M, MANUAL_TEN_K_SEC).join()
            holder.selectAnchor(
                holder.state.value.candidates
                    .single { it.source == AnchorSource.MANUAL },
            )
            val manual = holder.state.value
            assertEquals(predicted(manual, FULL_WEEKS - 1), manual.goalTime)
            assertTrue(
                assertNotNull(
                    manual.prefillHelp[Prefill.GOAL],
                ).startsWith("Predicted from VDOT ${formatOneDecimal(manual.vdot())} (Entered by hand, "),
            )
            session.close()
        }

    @Test
    fun `AC 172 a typed goal stays through distance and date changes and reloads, with no prediction help`() =
        runTest {
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder)

            holder.setGoalTime(TYPED)
            holder.setRaceDistance(MARATHON_M)
            holder.setRaceDate(bed.raceDate.plusWeeks(2))
            holder.load().join()

            val state = holder.state.value
            assertEquals(TYPED, state.goalTime)
            assertNull(state.prefillHelp[Prefill.GOAL])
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
            holder.setStartDate(bed.start.plusDays(2))
            holder.load().join()
            holder.previewNow().join()

            val state = holder.state.value
            assertEquals("" to null, state.goalTime to state.prefillHelp[Prefill.GOAL])
            val plan = assertNotNull(state.preview)
            assertNull(plan.spec.goalTimeSec)
            assertNull(DtoMapping.planRecord(plan, FOLDER_ID, OWNER, OWNER).goalTimeSec)
            session.close()
        }

    @Test
    fun `AC 174 and 175 without an anchor, or past the tables, the goal is blank with no help and nothing throws`() =
        runTest {
            bed.athlete(OWNER, race = false)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder)
            assertNull(holder.state.value.selectedAnchor)
            assertEquals("" to null, holder.state.value.goalTime to holder.state.value.prefillHelp[Prefill.GOAL])

            // A 3:21 mile resolves at its own VDOT, but not 2 VDOT faster, over 16 weeks.
            holder.addManualRace(bed.today.minusDays(3), METERS_PER_MILE, FAST_MILE_SEC).join()
            holder.setRaceDistance(METERS_PER_MILE)
            holder.setRaceDate(bed.raceDate.plusWeeks(4))
            val beyond = holder.state.value
            assertNotNull(GoalPrediction.predict(beyond.vdot(), METERS_PER_MILE, null), "the fixture resolves without a gain")
            assertEquals("" to null, beyond.goalTime to beyond.prefillHelp[Prefill.GOAL])
            session.close()
        }

    @Test
    fun `AC 176 Base, Maintenance and Post-race plans send no goal`() =
        runTest {
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder)
            assertTrue(
                holder.state.value.goalTime
                    .isNotEmpty(),
            )

            for (type in listOf(PlanType.BASE, PlanType.MAINTENANCE)) {
                holder.setPlanType(type)
                holder.previewNow().join()
                assertNull(assertNotNull(holder.state.value.preview, "$type").spec.goalTimeSec, "$type")
            }
            holder.setPlanType(PlanType.POST_RACE)
            holder.setPostRaceDate(bed.today.minusDays(2))
            holder.previewNow().join()
            assertNull(assertNotNull(holder.state.value.preview, "${holder.state.value.validation}").spec.goalTimeSec)
            session.close()
        }

    @Test
    fun `AC 177 switching A to B to A restores A's typed goal and B's cleared one, and writes no goal to prefs`() =
        runTest {
            bed.athlete(OWNER)
            bed.athlete(COACHED)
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
            assertEquals(help(coached), coached.prefillHelp[Prefill.GOAL], "untouched, so prefilled")
            assertEquals(predicted(coached, null), coached.goalTime, "an athlete with no draft is prefilled")
            holder.setGoalTime("")

            val owner = select(holder, OWNER, session)
            assertEquals(TYPED to null, owner.goalTime to owner.prefillHelp[Prefill.GOAL])
            val back = select(holder, COACHED, session)
            assertEquals("" to null, back.goalTime to back.prefillHelp[Prefill.GOAL])
            testScheduler.runCurrent()
            assertEquals(before, prefs(), "the preferences file is as it was before the goals were typed")
            session.close()
        }

    /** Each prefilled field's value and help line as the form holds them (SPEC AC 189). */
    private fun field(
        state: GeneratorState,
        field: Prefill,
    ): Pair<Any?, String?> =
        state.prefillHelp[field].let { help ->
            when (field) {
                Prefill.RUN_PATTERN -> listOf(state.runsPerWeek, state.unavailableDays, state.limitedWeekdays, state.longRunDay) to help
                Prefill.PLAN_TYPE -> state.planType to help
                Prefill.DOWN_WEEKS -> state.downWeekEvery to help
                Prefill.RACE_DISTANCE -> state.raceDistanceM to help
                Prefill.RACE_DATE -> state.raceDate to help
                Prefill.NAME -> state.name to help
                Prefill.GOAL -> state.goalTime to help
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
            Prefill.RACE_DATE -> holder.setRaceDate(bed.raceDate.plusWeeks(1))
            Prefill.NAME -> holder.setName("")
            Prefill.GOAL -> holder.setGoalTime(TYPED)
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
            assertEquals(edited.first to null, field(holder.state.value, field), "kept through the reload, with no help")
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
            holder.previewNow().join()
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
            assertEquals(listOf(HALF_MARATHON_M, later), listOf(state.raceDistanceM, state.raceDate))
            assertEquals("City 10K", state.name, "a name is only filled while blank")
            session.close()
        }

    @Test
    fun `AC 191 a prefilled goal builds the same request, plan and record as the same goal typed`() =
        runTest {
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder)
            holder.previewNow().join()
            val prefilled = assertNotNull(holder.state.value.preview)

            holder.setGoalTime(holder.state.value.goalTime)
            holder.previewNow().join()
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
            bed.athlete(OWNER)
            val (session, holder) = bed.holder(this)
            holder.load().join()
            bed.fillRace(holder)

            val state = holder.state.value
            assertEquals(predicted(state, FULL_WEEKS, weeksAway = 2), state.goalTime)
            assertTrue(assertNotNull(state.prefillHelp[Prefill.GOAL]).endsWith(" − 2 weeks away (+2%)"), state.prefillHelp[Prefill.GOAL])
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
