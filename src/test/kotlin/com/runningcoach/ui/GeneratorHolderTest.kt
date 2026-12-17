package com.runningcoach.ui

import androidx.compose.runtime.mutableStateOf
import com.runningcoach.app.AcceptService
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AppEvent
import com.runningcoach.app.AppEvents
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.CreateResult
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.app.PlanDetailsRead
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.RevisionService
import com.runningcoach.app.SessionGraph
import com.runningcoach.app.ThresholdWriter
import com.runningcoach.app.VerificationRunner
import com.runningcoach.app.WriteRecoveries
import com.runningcoach.app.testPlanDetailsWriter
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.SharedPlanDetailsBaseline
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.Availability
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.FitnessStartSource
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.LOOKBACK_WEEKS
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.NewTerritory
import com.runningcoach.domain.PlanGenerator
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.Rule
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WeekLevels
import com.runningcoach.domain.defaultStartDate
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.planWeeks
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.bodyText
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.weekEditIds
import com.runningcoach.testing.withBasis
import com.runningcoach.ui.GeneratorTestbed.Companion.COACHED
import com.runningcoach.ui.GeneratorTestbed.Companion.OWNER
import com.runningcoach.ui.components.DateInputState
import com.runningcoach.ui.components.UNAVAILABLE_DATE_MESSAGE
import com.runningcoach.ui.components.withCurrentDate
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.format
import kotlinx.datetime.minus
import kotlinx.datetime.toJavaDayOfWeek
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinLocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Path
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The run pattern's fields, which every edit to it leaves together. */
private val RUN_PATTERN_FIELDS = setOf(PlanRequestValidator.FIELD_RUNS_PER_WEEK, PlanRequestValidator.FIELD_LONG_RUN_DAY)

/** Each picker, stepper and toggle of the plan form, set as of today, with the fields it leaves. */
enum class PickerSetter(
    val fields: Set<String>,
    val set: (SharedGeneratorHolder, LocalDate) -> Unit,
) {
    RACE_DATE(setOf(PlanRequestValidator.FIELD_RACE_DATE), {
        h,
        day,
        ->
        h.setRaceDate(PlanRequestValidator.defaultStartDate(day).plusWeeks(12).toKotlinLocalDate())
    }),
    START_DATE(setOf(PlanRequestValidator.FIELD_START_DATE), {
        h,
        day,
        ->
        h.setStartDate(PlanRequestValidator.defaultStartDate(day).toKotlinLocalDate())
    }),
    RACE_DISTANCE(setOf(PlanRequestValidator.FIELD_RACE_DISTANCE), { h, _ -> h.setRaceDistance(TEN_K_M) }),
    DOWN_WEEKS(setOf(PlanRequestValidator.FIELD_DOWN_WEEKS), { h, _ -> h.setDownWeeks(null) }),
    POST_RACE_DATE(setOf(PlanRequestValidator.FIELD_RACE_DAY), { h, day -> h.setPostRaceDate(day.minusDays(2).toKotlinLocalDate()) }),
    RUNS_PER_WEEK(RUN_PATTERN_FIELDS, { h, _ -> h.setRunsPerWeek(4) }),
    LONG_RUN_DAY(RUN_PATTERN_FIELDS, { h, _ -> h.setLongRunDay(DayOfWeek.SATURDAY) }),
    UNAVAILABLE_DAY(RUN_PATTERN_FIELDS, { h, _ -> h.toggleUnavailableDay(DayOfWeek.MONDAY) }),
}

class GeneratorHolderTest {
    @TempDir
    lateinit var dir: Path

    private val bed by lazy { GeneratorTestbed(dir) }
    private val today get() = bed.today

    /** A distance-plan volume as the form shows it in miles. */
    private val miles: (Double) -> String = { Units.MILES.volume(VolumeUnit.DISTANCE_M, it) }

    /** The testbed's holder, generating on [compute] when given. */
    private fun TestScope.holder(
        compute: CoroutineDispatcher? = null,
        onWritten: () -> Unit = {},
        onPlanGenerated: () -> Unit = {},
    ): Pair<AthleteSession, SharedGeneratorHolder> = bed.holder(this, compute, onWritten = onWritten, onPlanGenerated = onPlanGenerated)

    /**
     * The owner's lookback: the 4 completed weeks before today's hold 20, 20, 15 and 23 km (10 + 8 km + a 5 km race),
     * a current volume a 5-run Daniels plan can start from; the current week's run never counts.
     */
    private fun ownerActivities(
        appliedPlanId: Long? = null,
        applied: () -> Long? = { appliedPlanId },
    ) {
        bed.server.on(HttpMethod.Get, "/athlete/$OWNER/training-plan") {
            respondJson("""{"training_plan_id":${applied()},"timezone":"UTC"}""")
        }
        bed.server.onJson(
            HttpMethod.Get,
            "/athlete/$OWNER/activities",
            body =
                """
                [{"id":"a5","start_date_local":"2027-03-02T07:00:00","type":"Run","distance":30000,"moving_time":9000},
                 {"id":"a4","start_date_local":"2027-02-28T09:00:00","type":"Run","distance":5000,"moving_time":1500,"elapsed_time":1500,"race":true},
                 {"id":"a2","start_date_local":"2027-02-24T07:00:00","type":"Run","distance":8000,"moving_time":2400},
                 {"id":"a1","start_date_local":"2027-02-23T07:00:00","type":"Run","distance":10000,"moving_time":3000},
                 {"id":"a3","start_date_local":"2027-02-16T07:00:00","type":"Run","distance":15000,"moving_time":7200},
                 {"id":"a6","start_date_local":"2027-02-09T07:00:00","type":"Run","distance":20000,"moving_time":6000},
                 {"id":"a7","start_date_local":"2027-02-02T07:00:00","type":"Run","distance":20000,"moving_time":6000}]
                """.trimIndent(),
        )
        bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities/.+", body = """[{"id":"a4","icu_intervals":[]}]""")
        bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
    }

    private fun coachedActivities() {
        bed.server.onJson(HttpMethod.Get, "/athlete/$COACHED/training-plan", body = """{"timezone":"UTC"}""")
        bed.server.onJson(
            HttpMethod.Get,
            "/athlete/$COACHED/activities",
            body = """[{"id":"b1","start_date_local":"2027-02-23T07:00:00","type":"Run","distance":12000,"moving_time":4000}]""",
        )
        bed.server.onJson(HttpMethod.Get, "/athlete/$COACHED/events", body = "[]")
    }

    /** Fills a valid 12-week 10K request on top of the loaded anchors and ceiling. */
    private fun SharedGeneratorHolder.fillValidForm() {
        val start = PlanRequestValidator.defaultStartDate(today)
        setName("Spring 10K")
        setRaceDate(start.plusWeeks(11).with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY.toJavaDayOfWeek())).toKotlinLocalDate())
        setRaceDistance(TEN_K_M)
    }

    @Test
    fun `AC 81 loading the generator and previewing a plan sends no POST, PUT or DELETE`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()

            holder.load().join()
            holder.fillValidForm()
            holder.setCeilingIn("${PlanFixtures.GENEROUS_CEILING}", 1.0).join()
            waitForPreview()

            val state = holder.state.value
            assertNull(state.error)
            assertEquals(AnchorSource.RACE, state.selectedAnchor?.source)
            assertNotNull(state.preview, "${state.validation} ${state.fieldErrors}")
            assertTrue(bed.server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `a folder owned by another athlete cannot supply the generator's shared ceiling`() =
        runTest {
            val foreignOwner = "i900099"
            bed.athlete(OWNER, appliedPlanId = 77)
            bed.server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/folders",
                body = """[{"id":77,"athlete_id":"$foreignOwner","name":"Foreign plan"}]""",
            )
            bed.store.update {
                it.copy(
                    plans =
                        mapOf(
                            "77" to
                                PlanRecord(
                                    77,
                                    OWNER,
                                    OWNER,
                                    MethodId.DANIELS.name,
                                    volumeCeilingMeters = 25_000.0,
                                    volumeCeilingMetersConfigured = true,
                                ),
                        ),
                )
            }
            val (session, holder) = holder()

            holder.load().join()

            assertEquals("", holder.state.value.ceiling.text)
            session.close()
        }

    @Test
    fun `generator load leaves a cross-device conflict notice for the following analysis`() =
        runTest {
            ownerActivities(appliedPlanId = 77)
            val previous = PlanRecord(77, OWNER, OWNER, MethodId.DANIELS.name, goalTimeSec = 3600)
            val local =
                previous.copy(
                    goalTimeSec = 3300,
                    sharedDetailsBaseline = SharedPlanDetailsBaseline.from(previous),
                    sharedDetailsPending = setOf(PlanDetailsBlock.GOAL),
                )
            val remote = previous.copy(goalTimeSec = 3500)
            bed.store.update { it.copy(plans = mapOf("77" to local)) }
            val description = PlanDetailsBlock.descriptionFor(remote, null)
            val descriptionJson = JsonPrimitive(description).toString()
            bed.server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/folders",
                body =
                    """[{"id":77,"athlete_id":"$OWNER","name":"Shared plan","start_date_local":"${bed.start}T00:00:00",""" +
                        """"description":$descriptionJson}]""",
            )
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = "[]")
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER", body = """{"id":"$OWNER","timezone":"UTC"}""")
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            val (session, holder) = holder()

            holder.load().join()

            val afterGenerator =
                bed.store
                    .load()
                    .plans
                    .getValue("77")
            assertEquals(local, afterGenerator, "generator load must not advance or consume the unseen notice")
            val analysis = AnalysisService(session).analyse(null, null)
            assertEquals(3300, analysis.record?.goalTimeSec)
            assertEquals(setOf(PlanDetailsBlock.GOAL), analysis.record?.sharedDetailsPending)
            assertEquals(SharedPlanDetailsBaseline.from(previous), analysis.record?.sharedDetailsBaseline)
            assertTrue(analysis.record?.sharedDetailsNotice == true)
            session.close()
        }

    // The owner's last 8 weeks (ownerActivities): Tuesday every week, its longest run each time, Wednesday and Sunday
    // in 1 of 4 weeks; a median of 1 run a week, raised to the 3 a plan needs.
    private val ownerRunDays = setOf(DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.SUNDAY)

    private fun GeneratorState.runPattern() = Triple(runsPerWeek, DayOfWeek.entries.toSet() - unavailableDays, longRunDay)

    @Test
    fun `runs per week, available days and the long-run day default from recent runs, and the preview builds with them`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()

            holder.load().join()

            val loaded = holder.state.value
            assertEquals(Triple(3, ownerRunDays, DayOfWeek.TUESDAY), loaded.runPattern())
            assertTrue(Prefill.RUN_PATTERN in loaded.prefilled)
            holder.fillValidForm()
            waitForPreview()
            val spec = assertNotNull(holder.state.value.preview, "${holder.state.value.fieldErrors}").spec
            assertEquals(
                Triple(
                    3,
                    (DayOfWeek.entries.toSet() - ownerRunDays).map { kotlinx.datetime.DayOfWeek.valueOf(it.name) }.toSet(),
                    kotlinx.datetime.DayOfWeek.TUESDAY,
                ),
                Triple(spec.runsPerWeek, spec.unavailableDays, spec.longRunDay),
            )
            session.close()
        }

    @Test
    fun `too little recent running keeps the fixed runs per week, days and long-run day`() =
        runTest {
            ownerActivities()
            coachedActivities()
            val (session, holder) = holder()
            holder.load().join()

            session.select(COACHED)
            testScheduler.runCurrent()

            val coached = holder.state.first { it.recentRuns.isNotEmpty() }
            assertEquals(Triple(5, DayOfWeek.entries.toSet(), DayOfWeek.SUNDAY), coached.runPattern())
            assertFalse(Prefill.RUN_PATTERN in coached.prefilled)
            session.close()
        }

    @Test
    fun `runs, days and long-run day the user set survive a reload, and each athlete gets its own defaults`() =
        runTest {
            ownerActivities()
            coachedActivities()
            val (session, holder) = holder()
            holder.load().join()

            holder.setRunsPerWeek(6)
            holder.toggleUnavailableDay(DayOfWeek.MONDAY)
            holder.setLongRunDay(DayOfWeek.SATURDAY)
            holder.load().join()

            val edited = holder.state.value
            assertEquals(Triple(6, ownerRunDays + DayOfWeek.MONDAY, DayOfWeek.SATURDAY), edited.runPattern())
            assertFalse(Prefill.RUN_PATTERN in edited.prefilled)
            session.select(COACHED)
            testScheduler.runCurrent()
            assertEquals(
                Triple(5, DayOfWeek.entries.toSet(), DayOfWeek.SUNDAY),
                holder.state.first { it.recentRuns.isNotEmpty() }.runPattern(),
            )
            session.select(OWNER)
            testScheduler.runCurrent()
            val again = holder.state.first { it.recentRuns.isNotEmpty() }
            assertEquals(Triple(3, ownerRunDays, DayOfWeek.TUESDAY), again.runPattern())
            assertTrue(Prefill.RUN_PATTERN in again.prefilled)
            session.close()
        }

    @Test
    fun `manual race Add callback uses the latest committed date`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            val selectedDate = mutableStateOf<kotlinx.datetime.LocalDate?>(today.minusDays(2).toKotlinLocalDate())
            val onAdd = { withCurrentDate(selectedDate) { holder.addManualRace(it, TEN_K_M, 1800.0) } }
            val input = DateInputState(selectedDate.value)
            val committed =
                assertNotNull(
                    input.type(
                        today.minusDays(1).toString(),
                        holder::manualRaceSelectable,
                    ),
                )
            selectedDate.value = committed

            val add = assertNotNull(onAdd())
            add.join()

            val recorded =
                bed.store
                    .load()
                    .athletes
                    .getValue(OWNER)
                    .manualRaceResults
                    .single()
            assertEquals(committed.toString(), recorded.date)
            session.close()
        }

    @Test
    fun `create actions do nothing when a date edit has cleared the preview`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()
            waitForPreview()
            assertNotNull(holder.state.value.preview)

            holder.setRaceDate(checkNotNull(holder.state.value.raceDate).plusDays(1))
            assertNull(holder.state.value.preview)
            holder.createOnly().join()
            holder.createAndApply().join()

            assertTrue(bed.server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `AC 59 AC 68 a blank ceiling previews with the safe-ramp peak, stays blank with it as the hint and the plan peaks there`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()
            assertEquals("", holder.state.value.ceiling.text)

            holder.setCeilingIn("  ", 1.0).join()
            waitForPreview()

            val state = holder.state.value
            val plan = assertNotNull(state.preview, "${state.validation} ${state.fieldErrors}")
            val peak = PlanGenerator.safeRampPeak(plan.spec)
            assertEquals(peak, plan.spec.volumeCeiling)
            assertEquals("  ", state.ceiling.text)
            assertEquals(peak, state.defaultCeiling)
            assertEquals(entryText(peak, METERS_PER_MILE), state.ceilingHint(METERS_PER_MILE))
            assertEquals(peak, plan.weeks.maxOf { it.volume }, METERS_PER_MILE)
            assertTrue(state.fieldErrors.isEmpty(), "${state.fieldErrors}")
            assertDefaultNotSaved(holder)
            session.close()
        }

    /**
     * Once any pending ceiling save has run, no override is stored and a reload shows the ceiling field blank again:
     * the default a blank field stands for is neither saved nor drafted (AC 68).
     */
    private suspend fun TestScope.assertDefaultNotSaved(holder: SharedGeneratorHolder) {
        testScheduler.advanceTimeBy(SharedGeneratorHolder.CEILING_SAVE_DELAY_MS + 1)
        testScheduler.runCurrent()
        assertNull(
            bed.store
                .load()
                .athletes[OWNER]
                ?.volumeCeilingMeters,
        )
        holder.load().join()
        assertTrue(
            holder.state.value.ceiling.text
                .isBlank(),
            holder.state.value.ceiling.text,
        )
    }

    @Test
    fun `AC 82 AC 75 a ceiling set for athlete A is stored and drafted for A only and athlete B still shows its default`() =
        runTest {
            ownerActivities()
            coachedActivities()
            val (session, holder) = holder()
            holder.load().join()

            holder.setCeilingIn("30000", 1.0).join()

            val athletes = bed.store.load().athletes
            assertEquals(30000.0, athletes[OWNER]?.volumeCeilingMeters)
            assertNull(athletes[COACHED])
            session.select(COACHED)
            testScheduler.runCurrent()
            assertEquals(
                "",
                holder.state
                    .first { it.recentRuns.isNotEmpty() }
                    .ceiling.text,
            )
            session.select(OWNER)
            testScheduler.runCurrent()
            assertEquals(
                "30000",
                holder.state
                    .first { it.ceiling.text.isNotEmpty() }
                    .ceiling.text,
            )
            session.close()
        }

    @Test
    fun `a ceiling typed in miles is stored in metres and shown as typed until the stored value changes elsewhere`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            assertEquals("", holder.state.value.ceilingText(Units.MILES.metres))

            holder.setCeilingIn("20.0", Units.MILES.metres).join()

            assertEquals("32186.88", holder.state.value.ceiling.text)
            assertEquals(
                32186.88,
                bed.store
                    .load()
                    .athletes[OWNER]
                    ?.volumeCeilingMeters,
            )
            assertEquals("20.0", holder.state.value.ceilingText(Units.MILES.metres))
            // Another unit shows the stored value converted, not the miles text.
            assertEquals("32.2", holder.state.value.ceilingText(Units.KILOMETRES.metres))

            // Singles has no draft or stored ceiling, so it shows blank for its default.
            holder.setMethod(MethodId.SINGLES)
            assertEquals("", holder.state.value.ceilingText(60.0))
            session.close()
        }

    @Test
    fun `AC 90 declining the replace prompt sends no POST, PUT or DELETE`() =
        runTest {
            ownerActivities(appliedPlanId = APPLIED_ID)
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/folders", body = "[]")
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()
            holder.setCeilingIn("${PlanFixtures.GENEROUS_CEILING}", 1.0).join()
            waitForPreview()

            holder.createAndApply().join()
            assertEquals(
                "plan $APPLIED_ID",
                holder.state.value.replacePrompt
                    ?.currentPlanName,
            )
            val requestsAtPrompt = bed.server.requests.size
            holder.declineReplace()

            assertNull(holder.state.value.replacePrompt)
            assertNull(holder.state.value.result)
            assertEquals(requestsAtPrompt, bed.server.requests.size)
            assertTrue(bed.server.writes().isEmpty())
            session.close()
        }

    /**
     * The owner's library: a folder list holding [existing] that grows with the POSTs, and an apply PUT that is echoed,
     * then [onApply].
     */
    private fun ownerWrites(
        existing: List<String> = emptyList(),
        onFolderPost: suspend () -> Unit = {},
        onApply: () -> Unit = {},
    ) {
        val folders =
            existing
                .map { JsonObject(Json.parseToJsonElement(it).jsonObject + ("athlete_id" to JsonPrimitive(OWNER))).toString() }
                .toMutableList()
        var nextFolderId = FOLDER_ID
        var nextWorkoutId = WORKOUT_ID_BASE
        bed.server.on(HttpMethod.Get, "/athlete/$OWNER/folders") { respondJson(folders.joinToString(",", "[", "]")) }
        bed.server.on(HttpMethod.Post, "/athlete/$OWNER/folders") { request ->
            onFolderPost()
            val description = Json.parseToJsonElement(String(request.body.toByteArray())).jsonObject["description"]
            val id = nextFolderId++
            folders += """{"id":$id,"athlete_id":"$OWNER","name":"Spring 10K","description":$description}"""
            respondJson("""{"id":$id,"name":"Spring 10K"}""")
        }
        bed.server.on(HttpMethod.Post, "/athlete/$OWNER/workouts") { respondJson("""{"id":${nextWorkoutId++}}""") }
        bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = "[]")
        bed.server.on(HttpMethod.Put, "/athlete/$OWNER/training-plan") { request ->
            onApply()
            respondJson(request.bodyText())
        }
        bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
    }

    @Test
    fun `a failed desktop plan write reloads the calendar while its launch still holds the shell lock`() =
        runTest {
            ownerActivities()
            // The first workout POST fails after a folder was created; SharedGeneratorHolder then re-reads folder names.
            bed.server.onJson(HttpMethod.Post, "/athlete/$OWNER/workouts", HttpStatusCode.BadRequest, "{}")
            ownerWrites()
            lateinit var generator: SharedGeneratorHolder
            var eventWasLocked = false
            val events = AppEvents()
            val (session, holder) =
                holder(
                    onWritten = {
                        eventWasLocked = generator.writeLaunches.value > 0
                        events.emit(AppEvent.PlanWritten)
                    },
                )
            generator = holder
            val graph = SessionGraph(session, WriteRecoveries())
            val calendar =
                CalendarHolder(
                    AppCalendarSession(session),
                    backgroundScope,
                    GraphCalendarServices(graph),
                    DesktopTimeOffSession(session, graph.availability),
                    AlwaysReadyCalendarEditGate(),
                    NoCalendarRecovery(),
                    onDeleted = { events.emit(AppEvent.CalendarEdited) },
                    onSpansChanged = { events.emit(AppEvent.SpansChanged) },
                    onMoved = { events.emit(AppEvent.CalendarEdited) },
                )
            calendar.withLock(LockState(listOf(LockSource(holder.writeLaunches, { it > 0 }))))
            events.followShared({ _, _ -> }, {}, {}, reloadCalendar = { calendar.reloadAfterChange() }) {}
            calendar.refresh().join()
            val readsBeforeWrite =
                bed.server.requests.count { it.method == HttpMethod.Get.value && it.path == "/athlete/$OWNER/training-plan" }

            holder.previewValidPlan()
            holder.createOnly().join()
            advanceUntilIdle()

            assertTrue(assertIs<CreateResult.Failure>(holder.state.value.result).failedCall.contains("/workouts"))
            assertTrue(eventWasLocked, "PlanWritten is emitted before writeLaunches unlocks")
            assertTrue(
                bed.server.requests.count {
                    it.method == HttpMethod.Get.value && it.path == "/athlete/$OWNER/training-plan"
                } > readsBeforeWrite,
                "the event reloaded the calendar while the producer's lock was busy",
            )
            session.close()
        }

    /** Loads the owner, fills a valid form and previews it. */
    private suspend fun SharedGeneratorHolder.previewValidPlan() {
        load().join()
        fillValidForm()
        setCeilingIn("${PlanFixtures.GENEROUS_CEILING}", 1.0).join()
        waitForPreview()
        assertNotNull(state.value.preview, "${state.value.validation} ${state.value.fieldErrors}")
    }

    @Test
    fun `a same-day plan applies that day's workout after a yesterday chart anchor`() =
        runTest {
            ownerActivities()
            bed.server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/wellness",
                body = """[{"id":"${today.minusDays(1)}","ctl":45.0,"atl":55.0},{"id":"$today","ctl":50.0,"atl":60.0}]""",
            )
            val (session, holder) = holder()
            try {
                holder.load().join()
                holder.fillValidForm()
                holder.setStartDate(today.toKotlinLocalDate())
                holder.state.value.unavailableDays
                    .toList()
                    .forEach(holder::toggleUnavailableDay)
                holder.setRunsPerWeek(DayOfWeek.entries.size)
                waitForPreview()

                val state = holder.state.value
                val plan = assertNotNull(state.preview, "${state.validation} ${state.fieldErrors}")
                val start = today.toKotlinLocalDate()
                val expectedLoad =
                    state.workoutLoads
                        .filterKeys { it.date == start }
                        .values
                        .sumOf { it.load }
                assertTrue(plan.workouts.any { it.date == start }, "the test plan has a workout today")
                assertTrue(expectedLoad > 0.0)
                assertEquals(50.0, state.startingFitness)
                assertEquals(60.0, state.startingFatigue)
                assertEquals(start.minus(1, kotlinx.datetime.DateTimeUnit.DAY), state.fitnessProjection.first().date)
                assertEquals(start, state.fitnessProjection[1].date)
                assertEquals(45.0, state.fitnessProjection.first().fitness)
                assertEquals(55.0, state.fitnessProjection.first().fatigue)
                assertEquals(expectedLoad, state.fitnessProjection[1].load, 0.0001)
            } finally {
                session.close()
            }
        }

    @Test
    fun `plan creation sends the automatically calculated starting CTL and ATL in the folder POST`() =
        runTest {
            ownerActivities()
            val start = bed.start.minusDays(1)
            bed.server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/wellness",
                body = """[{"id":"$start","ctl":51.6,"atl":47.4}]""",
            )
            ownerWrites()
            val (session, holder) = holder()
            try {
                holder.previewValidPlan()
                assertEquals(51.6, holder.state.value.startingFitness)
                assertEquals(47.4, holder.state.value.startingFatigue)
                holder.createOnly().join()

                assertIs<CreateResult.Success>(holder.state.value.result)
                val body =
                    Json
                        .parseToJsonElement(
                            bed.server
                                .writes()
                                .single { it.method == "POST" && it.path == "/athlete/$OWNER/folders" }
                                .body,
                        ).jsonObject
                assertEquals(
                    52,
                    body
                        .getValue("starting_ctl")
                        .jsonPrimitive.content
                        .toInt(),
                )
                assertEquals(
                    47,
                    body
                        .getValue("starting_atl")
                        .jsonPrimitive.content
                        .toInt(),
                )
            } finally {
                session.close()
            }
        }

    @Test
    fun `wellness failure omits unavailable starting CTL and ATL from the folder POST`() =
        runTest {
            ownerActivities()
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", HttpStatusCode.ServiceUnavailable, "{}")
            ownerWrites()
            val (session, holder) = holder()
            try {
                holder.previewValidPlan()
                assertTrue(
                    holder.state.value.startingFitnessSource in
                        setOf(FitnessStartSource.UNAVAILABLE, FitnessStartSource.PROJECTED_RUNS_UNAVAILABLE),
                )
                holder.createOnly().join()

                assertIs<CreateResult.Success>(holder.state.value.result)
                val body =
                    Json
                        .parseToJsonElement(
                            bed.server
                                .writes()
                                .single { it.method == "POST" && it.path == "/athlete/$OWNER/folders" }
                                .body,
                        ).jsonObject
                assertFalse("starting_ctl" in body)
                assertFalse("starting_atl" in body)
            } finally {
                session.close()
            }
        }

    @Test
    fun `unavailable values are omitted from folders while calculated values remain writable`() {
        val unavailableSources =
            listOf(
                FitnessStartSource.UNAVAILABLE,
                FitnessStartSource.PROJECTED_RUNS_UNAVAILABLE,
            )
        unavailableSources.forEach { source ->
            val untouched =
                GeneratorState(
                    startingFitness = 0.0,
                    startingFatigue = 0.0,
                    startingFitnessSource = source,
                )
            assertNull(untouched.folderStartingFitness(), "$source")
            assertNull(untouched.folderStartingFatigue(), "$source")
        }

        val calculated =
            GeneratorState(
                startingFitness = 12.5,
                startingFatigue = 8.5,
                startingFitnessSource = FitnessStartSource.TODAY,
            )
        assertEquals(12.5, calculated.folderStartingFitness())
        assertEquals(8.5, calculated.folderStartingFatigue())
    }

    @Test
    fun `QA-6 a kilometre user's preview is titled and written in km, and the record keeps the unit`() =
        runTest {
            ownerActivities()
            ownerWrites()
            val (session, holder) = holder()
            holder.setUnits(Units.KILOMETRES)
            holder.previewValidPlan()
            val mileText = Regex("""\d mi\b|\dmi\b|/mi\b""")

            val plan = assertNotNull(holder.state.value.preview)
            assertEquals(DistanceUnit.KM, plan.spec.distanceUnit)
            assertTrue(plan.workouts.none { mileText.containsMatchIn(it.name) }, plan.workouts.map { it.name }.toString())
            assertTrue(plan.workouts.any { it.name.endsWith(" km") }, plan.workouts.map { it.name }.toString())
            holder.createOnly().join()

            assertIs<CreateResult.Success>(holder.state.value.result)
            val posted =
                bed.server
                    .writes()
                    .filter { it.method == "POST" && it.path == "/athlete/$OWNER/workouts" }
                    .map { it.body }
            assertTrue(posted.isNotEmpty())
            assertTrue(posted.all { "/km" in it && !mileText.containsMatchIn(it) }, posted.first())
            assertEquals(
                "KM",
                bed.store
                    .load()
                    .plans.values
                    .single()
                    .distanceUnit,
            )
            // Back in miles, the preview is built again in miles.
            holder.setUnits(Units.MILES)
            waitForPreview()
            val miles = assertNotNull(holder.state.value.preview)
            assertTrue(miles.workouts.none { it.name.endsWith(" km") }, miles.workouts.map { it.name }.toString())
            session.close()
        }

    @Test
    fun `C-G9 a write whose athlete was selected away and back before it ran is refused, sending nothing`() =
        runTest {
            ownerActivities()
            ownerWrites()
            val (session, holder) = holder()
            holder.previewValidPlan()

            val write = holder.createOnly()
            session.select(COACHED)
            session.select(OWNER)
            write.join()

            assertEquals(emptyList(), bed.server.writes().map { "${it.method} ${it.path}" })
            session.close()
        }

    @Test
    fun `C-G3 C-G4 a gated plan builder loads only once the selected athlete's history is ready, and reloads only then`() =
        runTest {
            ownerActivities()
            coachedActivities()
            val ready = MutableStateFlow<String?>(null)
            val (session, holder) = bed.gatedHolder(this, ready)

            fun loads(athleteId: String) = bed.server.requests.count { it.path == "/athlete/$athleteId/training-plan" }

            holder.reload().join()
            session.select(COACHED)
            settle()
            assertEquals(0, loads(OWNER) + loads(COACHED))

            ready.value = COACHED
            settle { loads(COACHED) > 0 }
            val first = loads(COACHED)
            holder.reload().join()
            settle { loads(COACHED) > first }
            assertTrue(loads(COACHED) > first)

            // Another athlete selected waits for their own history, which another athlete's never stands in for.
            session.select(OWNER)
            holder.reload().join()
            settle()
            assertEquals(0, loads(OWNER))
            session.close()
        }

    @Test
    fun `a load still running when another athlete is selected, whose history isn't ready, fills in nothing of theirs`() =
        runTest {
            val answer = CompletableDeferred<Unit>()
            bed.server.on(HttpMethod.Get, "/athlete/$OWNER/activities") {
                answer.await()
                respondJson("[]")
            }
            ownerActivities()
            coachedActivities()
            val ready = MutableStateFlow<String?>(OWNER)
            val (session, holder) = bed.gatedHolder(this, ready)
            settle { bed.server.requests.any { it.path == "/athlete/$OWNER/activities" } }

            session.select(COACHED)
            settle()
            answer.complete(Unit)
            settle()

            assertNull(holder.state.value.today)
            assertEquals(emptyList(), holder.state.value.recentRuns)
            assertFalse(holder.state.value.loading)
            session.close()
        }

    /**
     * Runs the holder's coroutines until [done], letting the fake server's requests, which run on threads of its own, be
     * answered in real time; with no condition, for a short while, long enough for any request started to arrive.
     */
    private suspend fun TestScope.settle(done: () -> Boolean = { false }) {
        repeat(SETTLE_ROUNDS) {
            testScheduler.advanceUntilIdle()
            if (done()) return
            withContext(Dispatchers.Default) { delay(SETTLE_STEP_MS) }
        }
    }

    @Test
    fun `AC 83 create only from the generator writes the folder and workouts without an apply PUT`() =
        runTest {
            ownerActivities()
            ownerWrites()
            val (session, holder) = holder()
            holder.previewValidPlan()

            holder.createOnly().join()

            val state = holder.state.value
            assertNull(state.error)
            val result = assertIs<CreateResult.Success>(state.result)
            assertFalse(result.applied)
            assertEquals(
                "POST" to "/athlete/$OWNER/folders",
                bed.server
                    .writes()
                    .first()
                    .let { it.method to it.path },
            )
            assertTrue(bed.server.writes().none { it.method == "PUT" })
            session.close()
        }

    @Test
    fun `§0d AC 83 the optional goal time is stored in the created plan's record, and text that is no time is a field error`() =
        runTest {
            ownerActivities()
            ownerWrites()
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()
            holder.setCeilingIn("${PlanFixtures.GENEROUS_CEILING}", 1.0).join()

            holder.setGoalTime("52 min")
            waitForPreview()
            assertNotNull(holder.state.value.fieldErrors[SharedGeneratorHolder.FIELD_GOAL_TIME])
            assertNull(holder.state.value.preview)

            holder.setGoalTime("1:02:30")
            waitForPreview()
            holder.createOnly().join()

            assertIs<CreateResult.Success>(holder.state.value.result, "${holder.state.value}")
            assertEquals(
                3750,
                bed.store
                    .load()
                    .plans
                    .getValue(FOLDER_ID.toString())
                    .goalTimeSec,
            )
            session.close()
        }

    @Test
    fun `a goal time longer than a day is a field error, and the previewed plan carries an accepted goal`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()
            holder.setCeilingIn("${PlanFixtures.GENEROUS_CEILING}", 1.0).join()

            holder.setGoalTime("24:00:01")
            waitForPreview()
            assertEquals("Enter a goal time of at most 24:00:00.", holder.state.value.fieldErrors[SharedGeneratorHolder.FIELD_GOAL_TIME])
            assertNull(holder.state.value.preview)

            holder.setGoalTime("24:00:00")
            waitForPreview()
            assertNull(holder.state.value.fieldErrors[SharedGeneratorHolder.FIELD_GOAL_TIME])
            assertEquals(
                24 * 3600,
                holder.state.value.preview
                    ?.spec
                    ?.goalTimeSec,
            )

            holder.setGoalTime("")
            waitForPreview()
            assertNotNull(holder.state.value.preview)
            assertNull(
                holder.state.value.preview
                    ?.spec
                    ?.goalTimeSec,
            )
            assertTrue(bed.server.writes().isEmpty(), "${bed.server.writes()}")
            session.close()
        }

    @Test
    fun `a create and apply over the applied plan reloads the Dashboard and stales the analysis once written, not at its prompt`() =
        runTest {
            ownerActivities(appliedPlanId = APPLIED_ID)
            ownerWrites()
            // Only the Dashboard and the analysis read wellness, and the analysis only once it runs again.
            var wellnessRead: CompletableDeferred<Unit>? = null
            bed.server.on(HttpMethod.Get, "/athlete/$OWNER/wellness") {
                wellnessRead?.complete(Unit)
                respondJson("[]")
            }
            var markStale: () -> Unit = {}
            val events = AppEvents()
            // Wired as the shared shell wires them, on the same session.
            val (session, holder) = bed.holder(this, onWritten = { events.emit(AppEvent.PlanWritten) })
            lateinit var dashboard: DashboardHolder
            dashboard = DashboardHolder(session, backgroundScope)
            events.followShared({ _, _ -> }, { markStale() }, {}) { dashboard.refresh() }
            val verify = VerificationRunner(session)
            val suggestions =
                SuggestionsHolder(
                    DesktopSuggestionsSession(
                        session,
                        AnalysisService(session),
                        AcceptService(session, verify),
                        ThresholdWriter(session),
                        testPlanDetailsWriter(session),
                        RevisionService(session, PlanWriter(session, verify)),
                    ),
                    backgroundScope,
                    DesktopAcceptPolicy,
                    com.runningcoach.ui.AlwaysReadyPlanHistoryGate,
                )
            markStale = suggestions::markStale
            holder.previewValidPlan()
            dashboard.refresh().join()
            suggestions.analyse().join()
            holder.createAndApply().join()
            advanceUntilIdle()
            assertNotNull(holder.state.value.replacePrompt)
            assertFalse(suggestions.state.value.stale, "the prompt wrote nothing")
            val reloaded = CompletableDeferred<Unit>().also { wellnessRead = it }

            holder.confirmReplace().join()
            advanceUntilIdle()

            assertTrue(assertIs<CreateResult.Success>(holder.state.value.result).applied)
            reloaded.await()
            assertTrue(suggestions.state.value.stale, "the analysis runs again once Suggestions or the Dashboard shows")
            suggestions.analyseIfStale().join()
            assertFalse(suggestions.state.value.stale)
            session.close()
        }

    /** Suggestions wired to [holder]'s callbacks as the app wires them, on [session]. */
    private fun TestScope.suggestionsFor(session: AthleteSession): SuggestionsHolder {
        val verify = VerificationRunner(session)
        return SuggestionsHolder(
            DesktopSuggestionsSession(
                session,
                AnalysisService(session),
                AcceptService(session, verify),
                ThresholdWriter(session),
                testPlanDetailsWriter(session),
                RevisionService(session, PlanWriter(session, verify)),
            ),
            backgroundScope,
            DesktopAcceptPolicy,
            com.runningcoach.ui.AlwaysReadyPlanHistoryGate,
        )
    }

    /**
     * The applied plan [APPLIED_ID] and another folder [OTHER_ID] in the library, a Create and apply over the former that
     * applies [FOLDER_ID] once confirmed, and Suggestions told of it; returns the session, the builder and Suggestions.
     */
    private suspend fun TestScope.applyingOverPick(): Triple<AthleteSession, SharedGeneratorHolder, SuggestionsHolder> {
        var applied: Long? = APPLIED_ID
        ownerActivities { applied }
        ownerWrites(listOf("""{"id":$APPLIED_ID,"name":"Winter base"}""", """{"id":$OTHER_ID,"name":"Old plan"}""")) {
            applied = FOLDER_ID
        }
        bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
        bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER", body = """{"id":"$OWNER"}""")
        lateinit var suggestions: SuggestionsHolder
        val (session, holder) =
            bed.holder(this, onWritten = { suggestions.markStale() }, onApplied = { a, f -> suggestions.followApplied(a, f) })
        suggestions = suggestionsFor(session)
        holder.previewValidPlan()
        suggestions.analyse().join()
        return Triple(session, holder, suggestions)
    }

    @Test
    fun `RR-1 a create and apply keeps a Suggestions folder the user picked that was not the applied plan`() =
        runTest {
            val (session, holder, suggestions) = applyingOverPick()
            suggestions.selectFolder(OTHER_ID).join()
            assertEquals(
                OTHER_ID,
                suggestions.state.value.context
                    ?.folderId,
            )

            holder.createAndApply().join()
            advanceUntilIdle()
            holder.confirmReplace().join()
            advanceUntilIdle()

            assertTrue(assertIs<CreateResult.Success>(holder.state.value.result).applied)
            assertTrue(suggestions.state.value.stale)
            assertEquals(OTHER_ID, suggestions.state.value.selectedFolderId, "their pick")
            suggestions.analyseIfStale().join()
            assertEquals(
                OTHER_ID,
                suggestions.state.value.context
                    ?.folderId,
            )
            session.close()
        }

    @Test
    fun `RR-1 a create and apply follows from a Suggestions folder the user picked that was the plan it replaced`() =
        runTest {
            val (session, holder, suggestions) = applyingOverPick()
            suggestions.selectFolder(OTHER_ID).join()
            suggestions.selectFolder(APPLIED_ID).join()

            holder.createAndApply().join()
            advanceUntilIdle()
            holder.confirmReplace().join()
            advanceUntilIdle()

            assertEquals(FOLDER_ID, suggestions.state.value.selectedFolderId, "the plan the write applied")
            suggestions.analyseIfStale().join()
            assertEquals(
                FOLDER_ID,
                suggestions.state.value.context
                    ?.folderId,
            )
            session.close()
        }

    @Test
    fun `RR-1 a create-only write never moves the Suggestions folder`() =
        runTest {
            val (session, holder, suggestions) = applyingOverPick()
            assertEquals(APPLIED_ID, suggestions.state.value.selectedFolderId)

            holder.createOnly().join()
            advanceUntilIdle()

            assertFalse(assertIs<CreateResult.Success>(holder.state.value.result).applied)
            assertEquals(APPLIED_ID, suggestions.state.value.selectedFolderId)
            session.close()
        }

    @Test
    fun `RR-1 a write follows the plan it applied, a null plan only when an applying write's outcome is unknown`() {
        val report = VerificationReport(emptyList())
        val success = { applied: Boolean -> CreateResult.Success(FOLDER_ID, emptyList(), applied, report, folderName = "Spring 10K") }
        val after = CreateResult.Failure("POST /workouts", "POST /workouts failed. Created folder")
        val preflight = CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, "workout days do not match their dates")

        assertEquals(FOLDER_ID, appliedBy(success(true))?.folderId)
        assertNull(appliedBy(success(false)), "created only")
        assertNotNull(appliedBy(after)).also { assertNull(it.folderId, "unknown: whichever plan is applied") }
        assertNull(appliedBy(after, applying = false), "a Create-only write")
        assertNull(appliedBy(preflight), "failed before any write")
        assertNull(appliedBy(CreateResult.Busy))
    }

    @Test
    fun `COR-1 after a create and apply over the applied plan, the next analysis reads the new plan, not the one it replaced`() =
        runTest {
            var applied: Long? = APPLIED_ID
            ownerActivities { applied }
            // The replaced plan's folder stays in the library: a replace never removes a folder.
            ownerWrites(listOf("""{"id":$APPLIED_ID,"name":"Winter base"}""")) { applied = FOLDER_ID }
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER", body = """{"id":"$OWNER"}""")
            lateinit var suggestions: SuggestionsHolder
            val (session, holder) =
                bed.holder(this, onWritten = { suggestions.markStale() }, onApplied = { a, f -> suggestions.followApplied(a, f) })
            suggestions = suggestionsFor(session)
            holder.previewValidPlan()
            suggestions.analyse().join()
            assertEquals(
                APPLIED_ID,
                suggestions.state.value.context
                    ?.folderId,
                "the applied plan, before the write",
            )
            assertEquals(APPLIED_ID, suggestions.state.value.selectedFolderId)
            holder.createAndApply().join()
            advanceUntilIdle()
            assertNotNull(holder.state.value.replacePrompt)

            holder.confirmReplace().join()
            advanceUntilIdle()

            val written = assertIs<CreateResult.Success>(holder.state.value.result)
            assertTrue(written.applied)
            assertEquals(FOLDER_ID, written.folderId)
            assertTrue(suggestions.state.value.stale)
            suggestions.analyseIfStale().join()
            assertEquals(
                FOLDER_ID,
                suggestions.state.value.context
                    ?.folderId,
                "the new plan",
            )
            assertEquals(FOLDER_ID, suggestions.state.value.selectedFolderId)
            session.close()
        }

    @Test
    fun `COR-1 a write applied while an analysis of the old plan runs leaves the next analysis on the new plan`() =
        runTest {
            ownerActivities(appliedPlanId = APPLIED_ID)
            ownerWrites(listOf("""{"id":$APPLIED_ID,"name":"Winter base"}""", """{"id":$FOLDER_ID,"name":"Spring 10K"}"""))
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER", body = """{"id":"$OWNER"}""")
            val wellness = CompletableDeferred<Unit>()
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            bed.server.on(HttpMethod.Get, "/athlete/$OWNER/wellness") {
                wellness.await()
                respondJson("[]")
            }
            val (session, _) = bed.holder(this)
            val suggestions = suggestionsFor(session)
            suggestions.analyse().join()
            assertEquals(APPLIED_ID, suggestions.state.value.selectedFolderId)

            // The second analysis is held at its wellness read while the write's result comes in.
            val running = suggestions.analyse()
            testScheduler.runCurrent()
            suggestions.followApplied(OWNER, FOLDER_ID)
            wellness.complete(Unit)
            running.join()

            assertEquals(
                APPLIED_ID,
                suggestions.state.value.context
                    ?.folderId,
                "the analysis that began before it",
            )
            assertEquals(FOLDER_ID, suggestions.state.value.selectedFolderId, "kept for the next")
            assertTrue(suggestions.state.value.stale)
            // Another athlete's write changes nothing here.
            suggestions.followApplied(COACHED, APPLIED_ID)
            assertEquals(FOLDER_ID, suggestions.state.value.selectedFolderId)
            session.close()
        }

    @Test
    fun `RR-3 following quietly moves the next analysis to the applied plan without staling the one shown`() =
        runTest {
            ownerActivities(appliedPlanId = APPLIED_ID)
            val (session, _) = bed.holder(this)
            val suggestions = suggestionsFor(session)
            suggestions.selectFolder(APPLIED_ID).join()
            assertEquals(APPLIED_ID, suggestions.state.value.selectedFolderId)
            assertFalse(suggestions.state.value.stale)

            // An Away revision whose apply is unknown: the next analysis reads whichever plan is applied, and the open
            // screen keeps its "Accepting stopped" error rather than analysing again at once.
            suggestions.followApplied(OWNER, null, markStale = false)

            assertEquals(null, suggestions.state.value.selectedFolderId)
            assertFalse(suggestions.state.value.stale)
            session.close()
        }

    @Test
    fun `COR-3 and TEST-2 a create that failed after writing, or stopped on an exception, reloads the Dashboard and stales the analysis`() =
        runTest {
            ownerActivities(appliedPlanId = APPLIED_ID)
            val folders = mutableListOf<String>()
            bed.server.on(HttpMethod.Get, "/athlete/$OWNER/folders") { respondJson(folders.joinToString(",", "[", "]")) }
            bed.server.on(HttpMethod.Post, "/athlete/$OWNER/folders") {
                folders += """{"id":$FOLDER_ID,"athlete_id":"$OWNER","name":"Spring 10K"}"""
                respondJson("""{"id":$FOLDER_ID,"name":"Spring 10K"}""")
            }
            // The first workout POST is refused, so the first create fails having made its folder.
            bed.server.onJson(HttpMethod.Post, "/athlete/$OWNER/workouts", HttpStatusCode.BadRequest, "{}")
            bed.server.onJson(HttpMethod.Post, "/athlete/$OWNER/workouts", body = """{"id":$WORKOUT_ID_BASE}""")
            // The second create's read-back fails, which stops it on an exception after its writes.
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", HttpStatusCode.BadRequest, "{}")
            var wellnessRead: CompletableDeferred<Unit>? = null
            bed.server.on(HttpMethod.Get, "/athlete/$OWNER/wellness") {
                wellnessRead?.complete(Unit)
                respondJson("[]")
            }
            var staled = 0
            val applied = mutableListOf<Pair<String, Long?>>()
            val events = AppEvents()
            val (session, holder) =
                bed.holder(
                    this,
                    onWritten = {
                        events.emit(AppEvent.PlanWritten)
                    },
                    onApplied = { athlete, folder -> events.emit(AppEvent.PlanApplied(athlete, folder)) },
                )
            lateinit var dashboard: DashboardHolder
            dashboard = DashboardHolder(session, backgroundScope)
            events.followShared({ a, f -> applied += a to f }, { staled++ }, {}) { dashboard.refresh() }
            holder.previewValidPlan()
            dashboard.refresh().join()

            var reloaded = CompletableDeferred<Unit>().also { wellnessRead = it }
            holder.createOnly().join()
            advanceUntilIdle()
            assertIs<CreateResult.Failure>(holder.state.value.result)
            reloaded.await()
            assertEquals(1, staled, "a failure after the folder POST")
            // A Create-only write never applies a plan, so the analysis keeps its folder (RR-1).
            assertEquals(emptyList(), applied, "a Create-only failure")

            folders.clear()
            reloaded = CompletableDeferred<Unit>().also { wellnessRead = it }
            holder.createOnly().join()
            advanceUntilIdle()
            assertTrue(
                holder.state.value.error
                    .orEmpty()
                    .startsWith("Creating the plan stopped:"),
                holder.state.value.error,
            )
            reloaded.await()
            assertEquals(2, staled, "a write stopped on an exception")
            assertEquals(emptyList(), applied, "a Create-only write stopped")
            session.close()
        }

    @Test
    fun `AC 91 confirming the replace prompt applies the new plan and deletes nothing when the old plan has no workouts ahead`() =
        runTest {
            ownerActivities(appliedPlanId = APPLIED_ID)
            ownerWrites()
            val (session, holder) = holder()
            holder.previewValidPlan()
            holder.createAndApply().join()
            assertNotNull(holder.state.value.replacePrompt)
            assertTrue(bed.server.writes().isEmpty())

            holder.confirmReplace().join()

            val state = holder.state.value
            assertNull(state.replacePrompt)
            assertTrue(assertIs<CreateResult.Success>(state.result).applied)
            assertEquals(
                "PUT" to "/athlete/$OWNER/training-plan",
                bed.server
                    .writes()
                    .last()
                    .let { it.method to it.path },
            )
            assertTrue(bed.server.requests.none { it.method == "DELETE" })
            session.close()
        }

    /** Holds generation work until [release], so a test can change the form while a preview is being computed. */
    private class GatedDispatcher : CoroutineDispatcher() {
        private val tasks = mutableListOf<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            tasks += block
        }

        fun release() = tasks.toList().also { tasks.clear() }.forEach { it.run() }
    }

    @Test
    fun `AC 82 the lookback fetch starts on the Monday of its oldest week`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()

            holder.load().join()

            val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY.toJavaDayOfWeek()))
            val oldest =
                bed.server.requests
                    .first { it.path == "/athlete/$OWNER/activities" }
                    .query["oldest"]
            assertEquals(monday.minus(LOOKBACK_WEEKS.toLong(), ChronoUnit.WEEKS).toString(), oldest)
            session.close()
        }

    @Test
    fun `a start forty weeks away with no race date extends wellness once and finishes loading`() =
        runTest {
            ownerActivities()
            var wellnessReads = 0
            bed.server.on(HttpMethod.Get, "/athlete/$OWNER/wellness") {
                wellnessReads++
                if (wellnessReads >= 3) awaitCancellation()
                respondJson("[]")
            }
            val (session, holder) = holder()
            try {
                holder.load().join()
                assertEquals(1, wellnessReads)
                val initiallyReadThrough =
                    bed.server.requests
                        .last { it.path == "/athlete/$OWNER/wellness" }
                        .query["newest"]
                val futureStart = bed.start.plusWeeks(40).toKotlinLocalDate()
                assertEquals(
                    GeneratorDefaults.eventsThrough(today.toKotlinLocalDate(), null).toString(),
                    initiallyReadThrough,
                    "the initial Race has no race date, so the load uses the default bound",
                )
                val target = futureStart.minus(1, kotlinx.datetime.DateTimeUnit.DAY)
                assertTrue(target.toString() > initiallyReadThrough.orEmpty(), "$target > $initiallyReadThrough")

                holder.setStartDate(futureStart)
                assertEquals(futureStart, holder.state.value.startDate)
                settle { wellnessReads >= 2 && !holder.state.value.loading }

                assertEquals(
                    2,
                    wellnessReads,
                    "the extended wellness bound is fetched once, not reloaded forever; start=$futureStart, " +
                        "initial bound=$initiallyReadThrough",
                )
                assertEquals(2, bed.server.requests.count { it.path == "/athlete/$OWNER/training-plan" })
                assertFalse(holder.state.value.loading)
                assertNull(holder.state.value.preview, "a Race without a race date is still incomplete")
            } finally {
                session.close()
            }
        }

    @Test
    fun `AC 81 a preview computed for inputs edited meanwhile is dropped`() =
        runTest {
            ownerActivities()
            val gate = GatedDispatcher()
            val (session, holder) = holder(compute = gate)
            holder.load().join()
            holder.fillValidForm()
            holder.setCeilingIn("${PlanFixtures.GENEROUS_CEILING}", 1.0).join()

            // The scheduled preview starts, its generation held at the gate; the name edit comes while it computes.
            testScheduler.advanceTimeBy(SharedGeneratorHolder.AUTO_PREVIEW_DELAY_MS)
            testScheduler.runCurrent()
            holder.setName("Autumn 10K")
            gate.release()
            testScheduler.runCurrent()

            assertNull(holder.state.value.preview)
            assertEquals("Autumn 10K", holder.state.value.name)
            session.close()
        }

    @Test
    fun `AC 81 reloading the anchors and ceiling drops the preview built from the old ones`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.previewValidPlan()

            holder.load().join()

            assertNull(holder.state.value.preview)
            assertNull(holder.state.value.validation)
            session.close()
        }

    @Test
    fun `QA-2 a method switch keeps the suggested race distance, through a reload too, and a picked one`() =
        runTest {
            // 52 mi a week over 4 runs of 13 mi, 7.8 h, but only weeks of history: Daniels' marathon tier is met, while
            // Copeland's also needs 26 weeks of history, so Singles alone would suggest the half.
            steadyAthlete(OWNER, weeklyRuns = 4, runMiles = 13.0)
            val (session, holder) = holder()
            holder.load().join()
            val distance = { holder.state.value.raceDistanceM }
            assertEquals(MARATHON_M, distance())

            holder.setMethod(MethodId.SINGLES)
            assertEquals(MARATHON_M, distance(), "the race the runner aims at does not depend on the method")
            holder.load().join()
            assertEquals(MARATHON_M, distance(), "a reload keeps it")
            holder.setMethod(MethodId.DANIELS)
            assertEquals(MARATHON_M, distance())

            holder.setRaceDistance(TEN_K_M).join()
            holder.setMethod(MethodId.SINGLES)
            assertEquals(TEN_K_M, distance(), "a picked distance stays")
            session.close()
        }

    @Test
    fun `RR-2 overlapping writes for two athletes each mark their own plan's name taken in the library`() =
        runTest {
            ownerActivities()
            bed.athlete(COACHED)
            // The owner's first workout POST is held, after its folder POST has released the name lock.
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            bed.server.on(HttpMethod.Post, "/athlete/$OWNER/workouts") {
                reached.complete(Unit)
                release.await()
                respondJson("""{"id":$WORKOUT_ID_BASE}""")
            }
            ownerWrites()
            val race =
                PlanRequestValidator
                    .defaultStartDate(
                        today,
                    ).plusWeeks(11)
                    .with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY.toJavaDayOfWeek()))
            val (session, holder) = holder()
            holder.load().join()
            holder.setRaceDistance(TEN_K_M)
            holder.setRaceDate(race.toKotlinLocalDate())
            holder.setCeilingIn("${PlanFixtures.GENEROUS_CEILING}", 1.0).join()
            waitForPreview()
            val ownerName = holder.state.value.name
            val ownerWrite = holder.createOnly()
            reached.await()

            // The coached athlete's plan is written in full while the owner's write is held.
            session.select(COACHED)
            testScheduler.runCurrent()
            holder.load().join()
            holder.setRaceDistance(HALF_MARATHON_M)
            holder.setRaceDate(race.toKotlinLocalDate())
            holder.setCeilingIn("${PlanFixtures.GENEROUS_CEILING}", 1.0).join()
            waitForPreview()
            val coachedName = holder.state.value.name
            assertNotEquals(ownerName, coachedName)
            holder.createOnly().join()
            assertIs<CreateResult.Success>(holder.state.value.result, "${holder.state.value}")
            release.complete(Unit)
            ownerWrite.join()

            // The owner's folder took the owner's name, so the same race now defaults to the next free one.
            holder.setRaceDistance(TEN_K_M)
            assertEquals("$ownerName (2)", holder.state.value.name)
            holder.setRaceDistance(HALF_MARATHON_M)
            assertEquals("$coachedName (2)", holder.state.value.name)
            session.close()
        }

    @Test
    fun `RR-3 the library's names never hold up the load or the preview, and when unread Create says to choose another name`() =
        runTest {
            ownerActivities()
            val race =
                PlanRequestValidator
                    .defaultStartDate(
                        today,
                    ).plusWeeks(11)
                    .with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY.toJavaDayOfWeek()))
            val name = "10K · ${race.toKotlinLocalDate().format(Dates.shortMonthYear)}"
            // The load's read of the library is held, then refused.
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            bed.server.on(HttpMethod.Get, "/athlete/$OWNER/folders") {
                reached.complete(Unit)
                release.await()
                respondJson("{}", HttpStatusCode.Forbidden)
            }
            // By the time Create checks the name, the library holds a folder of it.
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/folders", body = """[{"id":1,"athlete_id":"$OWNER","name":"$name"}]""")
            val (session, holder) = holder()

            holder.load().join()
            reached.await()
            holder.setRaceDistance(TEN_K_M)
            holder.setRaceDate(race.toKotlinLocalDate())
            holder.setCeilingIn("${PlanFixtures.GENEROUS_CEILING}", 1.0).join()
            waitForPreview()
            assertNotNull(holder.state.value.preview, "the preview builds while the library is still being read")
            assertEquals(name, holder.state.value.name)

            release.complete(Unit)
            holder.createOnly().join()

            assertEquals(CreateResult.FolderExists(name), holder.state.value.result)
            assertEquals("A folder named \"$name\" already exists; choose another plan name.", folderExistsMessage(name))
            assertTrue(bed.server.writes().isEmpty(), "${bed.server.writes()}")
            session.close()
        }

    @Test
    fun `QA-8 a create that failed leaving a partial folder takes the next free default name, so Create works again`() =
        runTest {
            ownerActivities()
            val race =
                PlanRequestValidator
                    .defaultStartDate(
                        today,
                    ).plusWeeks(11)
                    .with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY.toJavaDayOfWeek()))
            val name = "10K · ${race.toKotlinLocalDate().format(Dates.shortMonthYear)}"
            val folders = mutableListOf<String>()
            bed.server.on(HttpMethod.Get, "/athlete/$OWNER/folders") { respondJson(folders.joinToString(",", "[", "]")) }
            bed.server.on(HttpMethod.Post, "/athlete/$OWNER/folders") { request ->
                val requestBody = request.bodyText()
                val written =
                    Regex("\"name\":\"([^\"]*)\"")
                        .find(requestBody)!!
                        .groupValues[1]
                val description = Json.parseToJsonElement(requestBody).jsonObject["description"]
                folders += """{"id":${FOLDER_ID + folders.size},"athlete_id":"$OWNER","name":"$written","description":$description}"""
                respondJson("""{"id":${FOLDER_ID + folders.size - 1},"name":"$written"}""")
            }
            // The first workout POST fails after the folder was made; the server then recovers.
            bed.server.onJson(HttpMethod.Post, "/athlete/$OWNER/workouts", HttpStatusCode.BadRequest, "{}")
            var nextWorkoutId = WORKOUT_ID_BASE
            bed.server.on(HttpMethod.Post, "/athlete/$OWNER/workouts") { respondJson("""{"id":${nextWorkoutId++}}""") }
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = "[]")
            val (session, holder) = holder()
            holder.load().join()
            holder.setRaceDistance(TEN_K_M)
            holder.setRaceDate(race.toKotlinLocalDate())
            holder.setCeilingIn("${PlanFixtures.GENEROUS_CEILING}", 1.0).join()
            waitForPreview()
            assertEquals(name, holder.state.value.name)

            holder.createOnly().join()
            advanceUntilIdle()

            assertIs<CreateResult.Failure>(holder.state.value.result, "the failure stays on screen")
            assertEquals("$name (2)", holder.state.value.name)
            assertEquals("$name (2)", holder.state.value.renamedTo)
            waitForPreview()
            holder.createOnly().join()
            val created = assertIs<CreateResult.Success>(holder.state.value.result, "${holder.state.value.result}")
            assertEquals("$name (2)", created.folderName)
            assertNull(holder.state.value.renamedTo)
            session.close()
        }

    @Test
    fun `AC 89 a replace prompt raised for an athlete switched away from is dropped`() =
        runTest {
            ownerActivities(appliedPlanId = APPLIED_ID)
            coachedActivities()
            lateinit var current: AthleteSession
            // The load reads the library's names; the write's folder check switches athletes.
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/folders", body = "[]")
            bed.server.on(HttpMethod.Get, "/athlete/$OWNER/folders") {
                current.select(COACHED)
                respondJson("[]")
            }
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            val (session, holder) = holder()
            current = session
            holder.previewValidPlan()

            holder.createAndApply().join()
            testScheduler.runCurrent()

            assertEquals(COACHED, session.selectedAthleteId.value)
            assertNull(holder.state.value.replacePrompt)
            assertNull(holder.state.value.result)
            session.close()
        }

    @Test
    fun `AC 89 a replace prompt confirmed after switching athletes sends nothing`() =
        runTest {
            ownerActivities(appliedPlanId = APPLIED_ID)
            ownerWrites()
            coachedActivities()
            val (session, holder) = holder()
            holder.previewValidPlan()
            holder.createAndApply().join()
            assertNotNull(holder.state.value.replacePrompt)

            // No runCurrent: the athlete-change reset has not run yet, so only the confirm guard stops the write.
            session.select(COACHED)
            holder.confirmReplace().join()

            assertTrue(bed.server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `AC 88 a write started before an athlete switch applies to the athlete it was started for and its result waits for them`() =
        runTest {
            ownerActivities()
            val folderStarted = CompletableDeferred<Unit>()
            val releaseFolder = CompletableDeferred<Unit>()
            ownerWrites(onFolderPost = {
                folderStarted.complete(Unit)
                releaseFolder.await()
            })
            coachedActivities()
            val (session, holder) = holder()
            holder.previewValidPlan()

            val write = holder.createAndApply()
            folderStarted.await()
            session.select(COACHED)
            session.client.getTrainingPlan(COACHED)
            releaseFolder.complete(Unit)
            write.join()
            testScheduler.runCurrent()

            assertEquals(
                listOf("/athlete/$OWNER/training-plan"),
                bed.server
                    .writes()
                    .filter { it.method == "PUT" }
                    .map { it.path },
            )
            assertNull(holder.state.value.result)
            session.select(OWNER)
            testScheduler.runCurrent()
            assertTrue(assertIs<CreateResult.Success>(holder.state.value.result).applied)
            session.close()
        }

    @Test
    fun `AC 82 ceilings edited for both methods within the save delay are both stored`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()

            val daniels = holder.setCeilingIn("30000", 1.0)
            holder.setMethod(MethodId.SINGLES)
            val singles = holder.setCeilingIn("9000", 1.0)
            daniels.join()
            singles.join()

            val stored =
                bed.store
                    .load()
                    .athletes
                    .getValue(OWNER)
            assertEquals(30000.0, stored.volumeCeilingMeters)
            assertEquals(9000.0, stored.volumeCeilingSeconds)
            session.close()
        }

    @Test
    fun `AC 92 a verification read failing after the writes is reported as an error`() =
        runTest {
            ownerActivities()
            val folders = mutableListOf<String>()
            bed.server.on(HttpMethod.Get, "/athlete/$OWNER/folders") { respondJson(folders.joinToString(",", "[", "]")) }
            bed.server.on(HttpMethod.Post, "/athlete/$OWNER/folders") {
                folders += """{"id":$FOLDER_ID,"name":"Spring 10K"}"""
                respondJson("""{"id":$FOLDER_ID,"name":"Spring 10K"}""")
            }
            bed.server.onJson(HttpMethod.Post, "/athlete/$OWNER/workouts", body = """{"id":$WORKOUT_ID_BASE}""")
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", HttpStatusCode.BadRequest, "{}")
            val (session, holder) = holder()
            holder.previewValidPlan()

            holder.createOnly().join()

            val state = holder.state.value
            assertTrue(state.error.orEmpty().startsWith("Creating the plan stopped:"), state.error)
            assertNull(state.result)
            session.close()
        }

    /** Holds the write's pre-write folder check until the returned gate completes; the load's read before it passes. */
    private fun gateFolderCheck(): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/folders", body = "[]")
        bed.server.on(HttpMethod.Get, "/athlete/$OWNER/folders") {
            gate.await()
            respondJson("[]")
        }
        return gate
    }

    @Test
    fun `AC 92 a write's result shows when its athlete is selected again before it finishes`() =
        runTest {
            ownerActivities()
            coachedActivities()
            val gate = gateFolderCheck()
            ownerWrites()
            val (session, holder) = holder()
            holder.previewValidPlan()

            val write = holder.createOnly()
            testScheduler.runCurrent()
            session.select(COACHED)
            testScheduler.runCurrent()
            session.select(OWNER)
            testScheduler.runCurrent()
            gate.complete(Unit)
            write.join()
            testScheduler.runCurrent()

            assertIs<CreateResult.Success>(holder.state.value.result)
            session.close()
        }

    @Test
    fun `AC 92 a write error kept while another athlete was selected is shown and survives the reload`() =
        runTest {
            ownerActivities()
            coachedActivities()
            val gate = gateFolderCheck()
            bed.server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/folders",
                body = """[{"id":$FOLDER_ID,"athlete_id":"$OWNER","name":"Spring 10K"}]""",
            )
            bed.server.onJson(HttpMethod.Post, "/athlete/$OWNER/folders", body = """{"id":$FOLDER_ID,"name":"Spring 10K"}""")
            bed.server.onJson(HttpMethod.Post, "/athlete/$OWNER/workouts", body = """{"id":$WORKOUT_ID_BASE}""")
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", HttpStatusCode.BadRequest, "{}")
            val (session, holder) = holder()
            holder.previewValidPlan()

            val write = holder.createOnly()
            testScheduler.runCurrent()
            session.select(COACHED)
            testScheduler.runCurrent()
            gate.complete(Unit)
            write.join()
            testScheduler.runCurrent()
            assertNull(holder.state.value.error)

            session.select(OWNER)
            testScheduler.runCurrent()
            holder.load().join()

            assertTrue(
                holder.state.value.error
                    .orEmpty()
                    .startsWith("Creating the plan stopped:"),
                holder.state.value.error,
            )
            session.close()
        }

    @Test
    fun `AC 89 a replace prompt for inputs edited while it was checked is dropped`() =
        runTest {
            ownerActivities(appliedPlanId = APPLIED_ID)
            val gate = gateFolderCheck()
            ownerWrites()
            val (session, holder) = holder()
            holder.previewValidPlan()

            val write = holder.createAndApply()
            testScheduler.runCurrent()
            holder.setName("Autumn 10K")
            gate.complete(Unit)
            write.join()

            assertNull(holder.state.value.replacePrompt)
            holder.confirmReplace().join()
            assertTrue(bed.server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `AC 82 a ceiling typed just before switching methods back and forth is kept`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()

            val save = holder.setCeilingIn("30000", 1.0)
            holder.setMethod(MethodId.SINGLES)
            holder.setMethod(MethodId.DANIELS)

            assertEquals("30000", holder.state.value.ceiling.text)
            save.join()
            session.close()
        }

    @Test
    fun `AC 89 a reload finishing while the replace prompt is open voids the prompt`() =
        runTest {
            ownerActivities(appliedPlanId = APPLIED_ID)
            ownerWrites()
            val (session, holder) = holder()
            holder.previewValidPlan()
            holder.createAndApply().join()
            assertNotNull(holder.state.value.replacePrompt)

            holder.load().join()

            assertNull(holder.state.value.replacePrompt)
            holder.confirmReplace().join()
            assertTrue(bed.server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `AC 82 AC 71 clearing the ceiling supersedes the pending save, removes a stored one and survives a method switch`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            holder.setCeilingIn("30000", 1.0).join()
            assertEquals(
                30000.0,
                bed.store
                    .load()
                    .athletes[OWNER]
                    ?.volumeCeilingMeters,
            )

            val typed = holder.setCeilingIn("32000", 1.0)
            val cleared = holder.setCeilingIn("", 1.0)
            holder.setMethod(MethodId.SINGLES)
            holder.setMethod(MethodId.DANIELS)
            typed.join()
            cleared.join()

            assertEquals("", holder.state.value.ceiling.text)
            assertNull(
                bed.store
                    .load()
                    .athletes[OWNER]
                    ?.volumeCeilingMeters,
            )
            // Whitespace is blank too, so it removes a stored override (AC 70).
            holder.setCeilingIn("30000", 1.0).join()
            holder.setCeilingIn("   ", 1.0).join()
            assertNull(
                bed.store
                    .load()
                    .athletes[OWNER]
                    ?.volumeCeilingMeters,
            )
            session.close()
        }

    /**
     * [athleteId]'s history: [weeklyRuns] runs of [runMiles] mi on consecutive days of each of the 4 completed weeks
     * before today's but the [emptyWeek]th, one run of [olderWeeks]' miles that many weeks back, a 5 km race this
     * Monday as the anchor, which no completed week counts, and the [events] JSON, or a failing events read for null.
     * Activities are answered for the dates each read asks for.
     */
    private fun steadyAthlete(
        athleteId: String,
        weeklyRuns: Int,
        runMiles: Double,
        events: String? = "[]",
        emptyWeek: Int? = null,
        olderWeeks: Map<Long, Double> = emptyMap(),
    ) {
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY.toJavaDayOfWeek()))

        fun run(
            id: String,
            day: LocalDate,
            miles: Double,
        ) = day to
            """{"id":"$id","start_date_local":"${day}T07:00:00","type":"Run","distance":${miles * METERS_PER_MILE},""" +
            """"moving_time":${(miles * EASY_SEC_PER_MILE).toInt()}}"""
        val runs =
            (1..COMPLETED_WEEKS)
                .filter { it != emptyWeek }
                .flatMap { week -> (0 until weeklyRuns).map { monday.minusWeeks(week.toLong()).plusDays(it.toLong()) } }
                .mapIndexed { i, day -> run("r$i", day, runMiles) } +
                olderWeeks.map { (weeks, miles) -> run("o$weeks", monday.minusWeeks(weeks), miles) }
        val race =
            monday to
                """{"id":"race","start_date_local":"${monday}T09:00:00","type":"Run","distance":5000,"moving_time":1500,""" +
                """"elapsed_time":1500,"race":true}"""
        bed.server.onJson(HttpMethod.Get, "/athlete/$athleteId/training-plan", body = """{"timezone":"UTC"}""")
        bed.server.on(HttpMethod.Get, "/athlete/$athleteId/activities") { request ->
            val range = LocalDate.parse(request.url.parameters["oldest"])..LocalDate.parse(request.url.parameters["newest"])
            respondJson((runs + race).filter { it.first in range }.joinToString(",", "[", "]") { it.second })
        }
        bed.server.onJson(HttpMethod.Get, "/athlete/$athleteId/activities/.+", body = """[{"id":"race","icu_intervals":[]}]""")
        if (events == null) {
            bed.server.onJson(HttpMethod.Get, "/athlete/$athleteId/events", status = HttpStatusCode.BadRequest, body = "{}")
        } else {
            bed.server.onJson(HttpMethod.Get, "/athlete/$athleteId/events", body = events)
        }
    }

    /** Loads the owner, fills a valid 3-run form with the ceiling [ceilingMiles] (blank for the default) and previews. */
    private suspend fun SharedGeneratorHolder.previewThreeRuns(ceilingMiles: String): GeneratorState {
        load().join()
        fillValidForm()
        setRunsPerWeek(3)
        setCeilingIn(ceilingMiles, METERS_PER_MILE).join()
        waitForPreview()
        return state.value
    }

    @Test
    fun `AC 146 AC 60 AC 61 a 50 mi ceiling from 20 mi with a 5 mi longest run keeps week 1 to 18 mi and warns why`() =
        runTest {
            steadyAthlete(OWNER, weeklyRuns = 4, runMiles = 5.0)
            val (session, holder) = holder()

            val state = holder.previewThreeRuns("50")

            val plan = assertNotNull(state.preview, "${state.validation} ${state.fieldErrors}")
            assertTrue(plan.weekVolume(plan.spec.weekIndex(1)) <= 18 * METERS_PER_MILE + 1e-6, "${plan.weeks}")
            val warning = assertNotNull(state.warning)
            // The plan peaks at its safe-ramp peak, the default the help text names, in its peak week.
            val peak = PlanGenerator.safeRampPeak(plan.spec)
            assertEquals(peak, warning.peak)
            assertEquals(peak, assertNotNull(state.defaultCeiling))
            assertEquals(peak, plan.weeks.maxOf { it.volume }, 1e-6)
            // A 12-week 10K plan from a Monday: 12 full weeks less race week, its whole taper, build.
            assertEquals(
                "Reaching 50.0 mi from 20.0 mi in 11 weeks exceeds the safe build rate; the plan will peak at ${miles(peak)}. " +
                    "Your longest week-1 run is 6.0 mi; your longest recent run is 5.0 mi.",
                warning.message(miles),
            )
            // In kilometres, the warning reads as the fields beside it do.
            val km = warning.message { Units.KILOMETRES.volume(VolumeUnit.DISTANCE_M, it) }
            assertTrue(km.startsWith("Reaching 80.5 km from 32.2 km in 11 weeks"), km)
            session.close()
        }

    @Test
    fun `AC 62 AC 64 the default ceiling draws no warning and the blank field shows the default`() =
        runTest {
            steadyAthlete(OWNER, weeklyRuns = 4, runMiles = 5.0)
            val (session, holder) = holder()
            holder.load().join()

            val state = holder.previewThreeRuns("")

            val peak = assertNotNull(state.defaultCeiling)
            assertNotNull(state.preview, "${state.validation} ${state.fieldErrors}")
            assertNull(state.warning)
            assertEquals(entryText(peak, METERS_PER_MILE), state.ceilingHint(METERS_PER_MILE))
            session.close()
        }

    @Test
    fun `AC 63 a ceiling below the current volume caps every week with no validation error`() =
        runTest {
            steadyAthlete(OWNER, weeklyRuns = 4, runMiles = 5.0)
            val (session, holder) = holder()

            val state = holder.previewThreeRuns("18")

            val plan = assertNotNull(state.preview, "${state.validation} ${state.fieldErrors}")
            assertTrue(state.fieldErrors.isEmpty(), "${state.fieldErrors}")
            assertTrue(plan.weeks.all { it.volume <= 18 * METERS_PER_MILE + 1e-6 }, "${plan.weeks}")
            session.close()
        }

    @Test
    fun `AC 65 an edited current volume is the one the generator receives, until a switch to another unit`() =
        runTest {
            steadyAthlete(OWNER, weeklyRuns = 4, runMiles = 5.0)
            val (session, holder) = holder()
            holder.load().join()
            assertEquals(20 * METERS_PER_MILE, assertNotNull(holder.state.value.computedCurrentVolume), 1e-6)

            holder.setCurrentVolumeIn("15", METERS_PER_MILE)
            assertEquals("15", holder.state.value.currentVolumeText(METERS_PER_MILE))
            assertNull(holder.state.value.currentVolumeHint(METERS_PER_MILE))
            holder.setMethod(MethodId.DANIELS)
            val state = holder.previewThreeRuns("")

            val spec = assertNotNull(state.preview, "${state.validation} ${state.fieldErrors}").spec
            assertEquals(15 * METERS_PER_MILE, spec.currentVolume, 1e-6)
            assertTrue(spec.basis.currentVolumeEdited)
            holder.setMethod(MethodId.SINGLES)
            assertEquals("", holder.state.value.currentVolume.text)
            assertEquals(
                (COMPLETED_WEEKS * 4 * 5 * EASY_SEC_PER_MILE.toInt() / COMPLETED_WEEKS).toDouble(),
                holder.state.value.computedCurrentVolume,
            )
            session.close()
        }

    @Test
    fun `AC 66 with no current volume and a blank ceiling nothing is generated and both fields ask for a value`() =
        runTest {
            steadyAthlete(OWNER, weeklyRuns = 0, runMiles = 5.0)
            val (session, holder) = holder()
            holder.load().join()
            assertEquals("", holder.state.value.currentVolume.text)

            holder.fillValidForm()
            waitForPreview()

            val state = holder.state.value
            assertEquals(PlanRequestValidator.NO_CURRENT_VOLUME_MESSAGE, state.fieldErrors[SharedGeneratorHolder.FIELD_CURRENT_VOLUME])
            assertEquals(PlanRequestValidator.NO_CEILING_MESSAGE, state.fieldErrors[PlanRequestValidator.FIELD_VOLUME_CEILING])
            assertNull(state.preview)
            assertNull(state.validation)
            session.close()
        }

    @Test
    fun `AC 67 with no completed runs an entered 12 mi over 3 runs gives a week 1 of about 12 mi with no run over 5 mi`() =
        runTest {
            steadyAthlete(OWNER, weeklyRuns = 0, runMiles = 5.0)
            val (session, holder) = holder()
            holder.load().join()
            holder.setCurrentVolumeIn("12", METERS_PER_MILE)

            val state = holder.previewThreeRuns("")

            val plan = assertNotNull(state.preview, "${state.validation} ${state.fieldErrors}")
            val week1 = plan.workouts.filter { it.weekIndex == plan.spec.weekIndex(1) }
            assertTrue(week1.all { PlanFixtures.stepVolume(it, VolumeUnit.DISTANCE_M) <= 5 * METERS_PER_MILE + 1e-6 }, "$week1")
            assertEquals(12 * METERS_PER_MILE, week1.sumOf { PlanFixtures.stepVolume(it, VolumeUnit.DISTANCE_M) }, METERS_PER_MILE)
            session.close()
        }

    @Test
    fun `a cleared ceiling stays blank through a reload and preview, hints the default and previews with it`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()
            holder.setCeilingIn("30", METERS_PER_MILE).join()

            holder.setCeilingIn("", METERS_PER_MILE).join()
            testScheduler.runCurrent()

            val default = assertNotNull(holder.state.value.defaultCeiling)
            assertEquals("", holder.state.value.ceilingText(METERS_PER_MILE))
            assertEquals(entryText(default, METERS_PER_MILE), holder.state.value.ceilingHint(METERS_PER_MILE))
            waitForPreview()
            val plan = assertNotNull(holder.state.value.preview, "${holder.state.value.validation} ${holder.state.value.fieldErrors}")
            assertEquals(PlanGenerator.safeRampPeak(plan.spec), plan.spec.volumeCeiling)
            assertEquals(default, plan.spec.volumeCeiling)
            assertNull(holder.state.value.warning)
            assertEquals("", holder.state.value.ceilingText(METERS_PER_MILE))
            // The owner's recent runs leave three weekdays available; a fourth run needs a fourth.
            holder.toggleUnavailableDay(DayOfWeek.SATURDAY)
            holder.setRunsPerWeek(4)
            holder.load().join()
            testScheduler.runCurrent()
            assertEquals("", holder.state.value.ceilingText(METERS_PER_MILE))
            // The hint is the 4-run plan's default, the peak its preview builds to.
            val fourRuns = assertNotNull(holder.state.value.defaultCeiling)
            assertEquals(entryText(fourRuns, METERS_PER_MILE), holder.state.value.ceilingHint(METERS_PER_MILE))
            waitForPreview()
            val fourRunPlan = assertNotNull(holder.state.value.preview).spec
            assertEquals(4, fourRunPlan.runsPerWeek)
            assertEquals(PlanGenerator.safeRampPeak(fourRunPlan), fourRuns)
            assertDefaultNotSaved(holder)
            session.close()
        }

    @Test
    fun `a typed ceiling is the one the plan is built with and the field shows it as typed`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()

            holder.setCeilingIn("30", METERS_PER_MILE).join()
            waitForPreview()

            val plan = assertNotNull(holder.state.value.preview, "${holder.state.value.validation} ${holder.state.value.fieldErrors}")
            assertEquals(30 * METERS_PER_MILE, plan.spec.volumeCeiling, 1e-6)
            assertEquals("30", holder.state.value.ceilingText(METERS_PER_MILE))
            session.close()
        }

    @Test
    fun `a ceiling typed at the default's value stays typed through a reload, not blank`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()
            testScheduler.runCurrent()
            val default = assertNotNull(holder.state.value.defaultCeiling)
            val hinted = entryText(default, METERS_PER_MILE)

            holder.setCeilingIn(hinted, METERS_PER_MILE).join()
            holder.load().join()

            assertEquals(hinted, holder.state.value.ceilingText(METERS_PER_MILE))
            session.close()
        }

    @Test
    fun `the volume hints show the default as the field takes it, its unit left to the suffix (COR-6)`() =
        runTest {
            steadyAthlete(OWNER, weeklyRuns = 4, runMiles = 5.0)
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()
            testScheduler.runCurrent()

            val miles = holder.state.value
            assertEquals("20", miles.currentVolumeHint(METERS_PER_MILE))
            assertEquals(entryText(assertNotNull(miles.defaultCeiling), METERS_PER_MILE), miles.ceilingHint(METERS_PER_MILE))
            assertFalse("mi" in assertNotNull(miles.ceilingHint(METERS_PER_MILE)))

            holder.setMethod(MethodId.SINGLES)
            testScheduler.runCurrent()

            // 20 mi of runs at 9:00/mi is 180 min, in the minutes the Singles field takes, not "3 h".
            val minutes = holder.state.value
            assertEquals("180", minutes.currentVolumeHint(SECONDS_PER_MINUTE.toDouble()))
            val ceilingHint = assertNotNull(minutes.ceilingHint(SECONDS_PER_MINUTE.toDouble()))
            assertTrue(Regex("""\d+(\.\d)?""").matches(ceilingHint), ceilingHint)
            assertEquals(
                assertNotNull(minutes.defaultCeiling) / SECONDS_PER_MINUTE,
                ceilingHint.toDouble(),
                0.05,
            )
            session.close()
        }

    @Test
    fun `adding a race result that gives the first anchor computes the blank ceiling's default (COR-5)`() =
        runTest {
            ownerActivities()
            coachedActivities()
            val (session, holder) = holder()
            session.select(COACHED)
            testScheduler.runCurrent()
            holder.state.first { it.recentRuns.isNotEmpty() && !it.loading }
            holder.fillValidForm()
            holder.setCurrentVolumeIn("20", METERS_PER_MILE)
            testScheduler.runCurrent()
            assertNull(holder.state.value.selectedAnchor)
            assertNull(holder.state.value.ceilingHint(METERS_PER_MILE))

            holder.addManualRace(today.minusDays(3).toKotlinLocalDate(), TEN_K_M, 2700.0).join()
            testScheduler.runCurrent()

            val default = assertNotNull(holder.state.value.defaultCeiling)
            assertNotNull(holder.state.value.selectedAnchor)
            assertEquals(entryText(default, METERS_PER_MILE), holder.state.value.ceilingHint(METERS_PER_MILE))
            waitForPreview()
            // The one 12 km run caps the default (NewTerritory) at the typed 20 mi, below the safe-ramp peak.
            val spec = assertNotNull(holder.state.value.preview).spec
            assertEquals(NewTerritory.defaultCeiling(spec, PlanGenerator.safeRampPeak(spec)), default)
            session.close()
        }

    @Test
    fun `a default computed for inputs changed meanwhile is never shown, and a name edit keeps the shown one (TEST-9)`() =
        runTest {
            steadyAthlete(OWNER, weeklyRuns = 4, runMiles = 5.0)
            val gate = GatedDispatcher()
            val (session, holder) = holder(compute = gate)
            holder.load().join()
            holder.fillValidForm()
            testScheduler.runCurrent()
            gate.release()
            testScheduler.runCurrent()
            val default = assertNotNull(holder.state.value.defaultCeiling)

            // A plan name does not change the default, so the hint stays and nothing is computed.
            holder.setName("Autumn 10K")
            assertEquals(default, holder.state.value.defaultCeiling)

            // 30 mi a week has a default; text that is no volume has none. The first must not land after the second.
            holder.setCurrentVolumeIn("30", METERS_PER_MILE)
            testScheduler.runCurrent()
            holder.setCurrentVolumeIn("abc", METERS_PER_MILE)
            gate.release()
            testScheduler.runCurrent()
            gate.release()
            testScheduler.runCurrent()

            assertNull(holder.state.value.defaultCeiling)
            assertNull(holder.state.value.ceilingHint(METERS_PER_MILE))
            session.close()
        }

    @Test
    fun `AC 72 non-numeric, zero and negative ceilings are field errors and the text is kept`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()

            for (text in listOf("abc", "0", "-5")) {
                holder.setCeilingIn(text, 1.0).join()
                waitForPreview()

                val state = holder.state.value
                assertNotNull(state.fieldErrors[PlanRequestValidator.FIELD_VOLUME_CEILING], text)
                assertEquals(text, state.ceiling.text)
                assertNull(state.preview, text)
            }
            session.close()
        }

    @Test
    fun `AC 73 a ceiling below the plan's minimum names the minimum`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()

            holder.setCeilingIn("3", METERS_PER_MILE).join()
            waitForPreview()

            val error =
                holder.state.value.fieldErrors[PlanRequestValidator.FIELD_VOLUME_CEILING]
                    .orEmpty()
            assertTrue("must be at least" in error, error)
            session.close()
        }

    @Test
    fun `AC 74 switching method with a blank ceiling previews with the new method's default in its unit`() =
        runTest {
            steadyAthlete(OWNER, weeklyRuns = 5, runMiles = 6.0)
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()

            holder.setMethod(MethodId.SINGLES)
            waitForPreview()

            val singles = assertNotNull(holder.state.value.preview, "${holder.state.value.validation} ${holder.state.value.fieldErrors}")
            assertEquals(MethodId.SINGLES, singles.spec.method.id)
            assertEquals(PlanGenerator.safeRampPeak(singles.spec), singles.spec.volumeCeiling)
            holder.setMethod(MethodId.DANIELS)
            assertEquals("", holder.state.value.ceiling.text)
            waitForPreview()
            val daniels = assertNotNull(holder.state.value.preview)
            assertEquals(PlanGenerator.safeRampPeak(daniels.spec), daniels.spec.volumeCeiling)
            session.close()
        }

    @Test
    fun `AC 70 clearing the ceiling removes the override, so the analysis holds the applied plan to its stored peak`() =
        runTest {
            ownerActivities(appliedPlanId = APPLIED_ID)
            val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY.toJavaDayOfWeek()))
            var folderDescription: String? = null
            bed.server.on(HttpMethod.Get, "/athlete/$OWNER/folders") {
                val description =
                    folderDescription?.let {
                        kotlinx.serialization.json
                            .JsonPrimitive(it)
                            .toString()
                    } ?: "null"
                respondJson(
                    """[{"id":$APPLIED_ID,"name":"Spring block","athlete_id":"$OWNER","start_date_local":"${monday}T00:00:00","description":$description}]""",
                )
            }
            bed.server.on(HttpMethod.Put, "/athlete/$OWNER/folders/$APPLIED_ID") { request ->
                val body = Json.parseToJsonElement(request.bodyText()).jsonObject
                assertEquals(setOf("id", "name", "description"), body.keys)
                folderDescription = body.getValue("description").jsonPrimitive.content
                respondJson(request.bodyText())
            }
            // A 22 km week from today: an 8 km easy run and a 14 km long run.
            bed.server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/workouts",
                body =
                    listOf(1 to "Easy" to 8000, 2 to "Long" to 14000).joinToString(",", "[", "]") { (idName, metres) ->
                        val (id, name) = idName
                        """{"id":$id,"folder_id":$APPLIED_ID,"day":${id * 2 + 2},"name":"$name",""" +
                            """"workout_doc":{"steps":[{"text":"$name","distance":$metres}]}}"""
                    },
            )
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER", body = """{"id":"$OWNER"}""")
            bed.store.update {
                val record = PlanRecord(APPLIED_ID, OWNER, OWNER, MethodId.DANIELS.name, peakCeiling = RECORD_PEAK_M)
                it.copy(plans = mapOf("$APPLIED_ID" to record))
            }
            val (session, holder) = holder()
            holder.load().join()
            holder.setCeilingIn("10000", 1.0).join()
            assertEquals(
                null,
                bed.store
                    .load()
                    .athletes[OWNER]
                    ?.volumeCeilingMeters,
            )
            val editedPlan =
                bed.store
                    .load()
                    .plans
                    .getValue("$APPLIED_ID")
            assertEquals(10000.0, editedPlan.volumeCeilingMeters)
            assertTrue(editedPlan.volumeCeilingMetersConfigured)
            assertEquals(
                10000.0,
                assertIs<PlanDetailsRead.Found>(
                    PlanDetailsBlock.read(folderDescription, OWNER, OWNER, APPLIED_ID),
                ).record.volumeCeilingMeters,
            )

            holder.setCeilingIn("", 1.0).join()

            val clearedPlan =
                bed.store
                    .load()
                    .plans
                    .getValue("$APPLIED_ID")
            assertNull(clearedPlan.volumeCeilingMeters)
            assertTrue(clearedPlan.volumeCeilingMetersConfigured)
            val rule1 = AnalysisService(session).analyse(null, null).suggestions.filter { it.ruleId == RuleIds.rule(1) }
            assertEquals(listOf(1L), rule1.weekEditIds())
            assertTrue("over the 12.4 mi ceiling" in rule1.single().reason, rule1.single().reason)
            session.close()
        }

    @Test
    fun `a ceiling save busy result is not shown after switching athletes during the debounce`() =
        runTest {
            ownerActivities(appliedPlanId = APPLIED_ID)
            coachedActivities()
            val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY.toJavaDayOfWeek()))
            bed.server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/folders",
                body = """[{"id":$APPLIED_ID,"name":"Spring block","athlete_id":"$OWNER","start_date_local":"${monday}T00:00:00"}]""",
            )
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = "[]")
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            bed.server.onJson(HttpMethod.Get, "/athlete/$OWNER", body = """{"id":"$OWNER"}""")
            bed.store.update {
                it.copy(plans = mapOf("$APPLIED_ID" to PlanRecord(APPLIED_ID, OWNER, OWNER, MethodId.DANIELS.name)))
            }
            val (session, holder) = holder()
            holder.load().join()

            val locked = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val blocker =
                launch {
                    session.writes.runOrBusy(OWNER, Unit) {
                        locked.complete(Unit)
                        release.await()
                    }
                }
            locked.await()

            val save = holder.setCeilingIn("10000", 1.0)
            testScheduler.runCurrent()
            session.select(COACHED)
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(SharedGeneratorHolder.CEILING_SAVE_DELAY_MS + 1)
            testScheduler.runCurrent()
            save.join()

            assertNull(holder.state.value.error)
            release.complete(Unit)
            blocker.join()
            session.close()
        }

    @Test
    fun `AC 40 a completed week with no runs leaves the prefilled current volume when a holiday covers it`() =
        runTest {
            val holiday =
                """[{"id":8,"category":"HOLIDAY","start_date_local":"2027-02-15T00:00:00","end_date_local":"2027-02-21T00:00:00",""" +
                    """"name":"Beach"}]"""
            steadyAthlete(OWNER, weeklyRuns = 4, runMiles = 5.0, events = holiday, emptyWeek = 2)
            steadyAthlete(COACHED, weeklyRuns = 4, runMiles = 5.0, emptyWeek = 2)
            val (session, holder) = holder()

            holder.load().join()

            assertEquals("20", holder.state.value.currentVolumeHint(METERS_PER_MILE))
            // Uncovered, the empty week counts: 3 weeks of 20 mi over 4.
            session.select(COACHED)
            testScheduler.runCurrent()
            val coached = holder.state.first { it.recentRuns.isNotEmpty() && !it.loading }
            assertEquals("15", coached.currentVolumeHint(METERS_PER_MILE))
            session.close()
        }

    @Test
    fun `AC 15 a Limited away period in the preferences leaves its run week out of the computed current volume`() =
        runTest {
            // 20 mi weeks but the second-last, which has no runs: 15 mi a week over the four.
            steadyAthlete(OWNER, weeklyRuns = 4, runMiles = 5.0, emptyWeek = 2)
            val runWeek = mondayOnOrBefore(today).minusWeeks(1)
            val limited = AwayPeriodRecord("${runWeek.plusDays(2)}", "${runWeek.plusDays(3)}", "LIMITED", maxMinutes = 30)
            bed.store.save(AppPreferences(athletes = mapOf(OWNER to AthleteSettings(awayPeriods = listOf(limited)))))
            val (session, holder) = holder()

            holder.load().join()

            // The three other weeks: 20, 0 and 20 mi.
            assertEquals(40.0 / 3 * METERS_PER_MILE, assertNotNull(holder.state.value.computedCurrentVolume), 1e-6)
            session.close()
        }

    @Test
    fun `AC 15 saving or deleting an away period in Settings refreshes the plan builder's inputs with no manual reload`() =
        runTest {
            // 20 mi weeks but the second-last, which has no runs: 15 mi a week over the four.
            steadyAthlete(OWNER, weeklyRuns = 4, runMiles = 5.0, emptyWeek = 2)
            val (session, holder) = holder()
            holder.load().join()
            assertEquals(15.0 * METERS_PER_MILE, assertNotNull(holder.state.value.computedCurrentVolume), 1e-6)
            // Wired as the app wires them.
            val away = testAwayPeriodsHolder(session, backgroundScope) { holder.load() }
            testScheduler.runCurrent()
            away.load().join()
            val runWeek = mondayOnOrBefore(today).minusWeeks(1)

            away.startAdd()
            away.setFirst(runWeek.plusDays(2).toKotlinLocalDate())
            away.setLast(runWeek.plusDays(3).toKotlinLocalDate())
            away.setAvailability(Availability.LIMITED)
            away.save().join()

            // The three other weeks: 20, 0 and 20 mi.
            assertEquals(40.0 / 3 * METERS_PER_MILE, assertNotNull(holder.reloaded().computedCurrentVolume), 1e-6)

            away
                .delete(
                    away.state.value.rows
                        .single(),
                ).join()

            assertEquals(15.0 * METERS_PER_MILE, assertNotNull(holder.reloaded().computedCurrentVolume), 1e-6)
            session.close()
        }

    @Test
    fun `an away-period save voids the preview and replace prompt while the reload runs and after it fails (RR-1)`() =
        runTest {
            ownerActivities(appliedPlanId = APPLIED_ID)
            ownerWrites()
            val (session, holder) = holder()
            holder.previewValidPlan()
            holder.createAndApply().join()
            assertNotNull(holder.state.value.replacePrompt)
            assertNotNull(holder.state.value.preview)
            // The reload's first activity read answers; its second is held, then fails.
            val gate = CompletableDeferred<Unit>()
            bed.server.on(HttpMethod.Get, "/athlete/$OWNER/activities") {
                gate.await()
                respondJson("{}", HttpStatusCode.BadRequest)
            }
            val away = testAwayPeriodsHolder(session, backgroundScope) { holder.load() }
            testScheduler.runCurrent()
            away.load().join()
            away.startAdd()
            away.setFirst(today.plusDays(7).toKotlinLocalDate())
            away.setLast(today.plusDays(9).toKotlinLocalDate())
            away.save().join()

            val loading = holder.state.first { it.loading }
            assertNull(loading.preview)
            assertNull(loading.replacePrompt)
            assertFalse(loading.canWrite)
            holder.createOnly().join()
            holder.confirmReplace().join()
            assertTrue(bed.server.writes().isEmpty(), "${bed.server.writes()}")

            gate.complete(Unit)
            val failed = holder.state.first { !it.loading }
            assertNotNull(failed.error)
            waitForPreview()
            holder.createOnly().join()
            holder.confirmReplace().join()

            assertNull(holder.state.value.preview)
            assertFalse(holder.state.value.canWrite)
            assertTrue(bed.server.writes().isEmpty(), "${bed.server.writes()}")
            session.close()
        }

    @Test
    fun `AC 59 AC 68 a blank ceiling's default follows the inputs, so a later preview builds with the new default`() =
        runTest {
            // A 40 mi week half a year back keeps the new-territory cap (60 mi) above every default here.
            steadyAthlete(OWNER, weeklyRuns = 4, runMiles = 5.0, olderWeeks = mapOf(26L to 40.0))
            val (session, holder) = holder()
            val first = holder.previewThreeRuns("")
            val default = assertNotNull(first.defaultCeiling)
            assertEquals("", first.ceiling.text)

            holder.setCurrentVolumeIn("30", METERS_PER_MILE)

            // The old default no longer stands for these inputs, so the hint waits for the new one.
            assertNull(holder.state.value.ceilingHint(METERS_PER_MILE))
            testScheduler.runCurrent()
            val next = assertNotNull(holder.state.value.defaultCeiling)
            assertTrue(next > default, "$next $default")
            waitForPreview()
            val plan = assertNotNull(holder.state.value.preview, "${holder.state.value.validation} ${holder.state.value.fieldErrors}")
            val peak = PlanGenerator.safeRampPeak(plan.spec)
            assertEquals(next, peak)
            assertEquals(peak, plan.spec.volumeCeiling)
            assertEquals("", holder.state.value.ceiling.text)
            // The plan is built from the typed 30 mi, but the spike guard holds week 1's three runs to 1.3 times the
            // athlete's recorded 5 mi runs, 6.5 mi each.
            assertEquals(30 * METERS_PER_MILE, plan.spec.currentVolume, 1e-6)
            val week1 = plan.weekVolume(plan.spec.weekIndex(1))
            assertTrue(week1 in 18.5 * METERS_PER_MILE..3 * 6.5 * METERS_PER_MILE + 1e-6, "${plan.weeks}")
            assertNull(holder.state.value.warning)

            val start = PlanRequestValidator.defaultStartDate(today)
            holder.setRaceDate(
                start.plusWeeks(15).with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY.toJavaDayOfWeek())).toKotlinLocalDate(),
            )
            waitForPreview()
            val longer = assertNotNull(holder.state.value.preview).spec
            assertEquals(PlanGenerator.safeRampPeak(longer), longer.volumeCeiling)
            assertTrue(longer.volumeCeiling > peak)
            session.close()
        }

    @Test
    fun `a calendar that cannot be read leaves current volume without spans, with a note, and the builder still works`() =
        runTest {
            steadyAthlete(OWNER, weeklyRuns = 4, runMiles = 5.0, events = null)
            val (session, holder) = holder()

            val state = holder.previewThreeRuns("")

            assertNull(state.error)
            assertEquals(SharedGeneratorHolder.CALENDAR_UNREAD_NOTE, state.calendarNote)
            assertEquals("20", state.currentVolumeHint(METERS_PER_MILE))
            assertNotNull(state.preview, "${state.validation} ${state.fieldErrors}")
            session.close()
        }

    @Test
    fun `the past year's biggest week counts a block older than the 26-week lookback`() =
        runTest {
            // 40 mi weeks 30 to 32 weeks back, beyond the anchors' lookback.
            steadyAthlete(OWNER, weeklyRuns = 4, runMiles = 5.0, olderWeeks = (30L..32L).associateWith { 40.0 })
            val (session, holder) = holder()

            val state = holder.previewThreeRuns("")

            val spec = assertNotNull(state.preview, "${state.validation} ${state.fieldErrors}").spec
            assertEquals(40 * METERS_PER_MILE, assertNotNull(spec.basis.peakWeek), 1e-6)
            session.close()
        }

    @Test
    fun `AC 65 clearing the current volume goes back to the computed one, which a refresh keeps computing`() =
        runTest {
            steadyAthlete(OWNER, weeklyRuns = 4, runMiles = 5.0)
            val (session, holder) = holder()
            holder.load().join()
            holder.setCurrentVolumeIn("30", METERS_PER_MILE)
            assertEquals("30", holder.state.value.currentVolumeText(METERS_PER_MILE))

            holder.setCurrentVolumeIn("", METERS_PER_MILE)

            assertEquals(20 * METERS_PER_MILE, assertNotNull(holder.state.value.currentVolumeValue), 1e-6)
            // The field stays blank, the computed volume its hint.
            assertEquals("", holder.state.value.currentVolumeText(METERS_PER_MILE))
            assertEquals("20", holder.state.value.currentVolumeHint(METERS_PER_MILE))
            holder.load().join()
            assertEquals("20", holder.state.value.currentVolumeHint(METERS_PER_MILE))
            assertEquals("", holder.state.value.currentVolumeText(METERS_PER_MILE))
            val state = holder.previewThreeRuns("")
            assertNull(state.fieldErrors[SharedGeneratorHolder.FIELD_CURRENT_VOLUME])
            val spec = assertNotNull(state.preview, "${state.validation} ${state.fieldErrors}").spec
            assertEquals(20 * METERS_PER_MILE, spec.currentVolume, 1e-6)
            assertFalse(spec.basis.currentVolumeEdited)
            // Nothing writes the computed volume into the field, a preview included.
            assertEquals("", state.currentVolumeText(METERS_PER_MILE))
            session.close()
        }

    @Test
    fun `§0e AC 93 AC 94 AC 96 AC 98 picked and typed dates set the state, pickers offer their dates, a Wednesday start is fine`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()
            holder.setCeilingIn("${PlanFixtures.GENEROUS_CEILING}", 1.0).join()
            val wednesday = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.WEDNESDAY.toJavaDayOfWeek()))
            val race = wednesday.plusWeeks(11).with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY.toJavaDayOfWeek()))

            assertTrue(holder.startSelectable(today.toKotlinLocalDate()))
            assertFalse(holder.startSelectable(today.minusDays(1).toKotlinLocalDate()))
            assertTrue(holder.manualRaceSelectable(today.toKotlinLocalDate()))
            assertFalse(holder.manualRaceSelectable(today.plusDays(1).toKotlinLocalDate()))
            // As the date fields pass them on: the start picked, the race typed and never blurred before Preview.
            holder.setStartDate(assertNotNull(DateInputState(holder.state.value.startDate).pick(wednesday.toKotlinLocalDate())))
            holder.setRaceDate(assertNotNull(DateInputState(holder.state.value.raceDate).type(race.toString(), holder::raceSelectable)))
            assertFalse(holder.raceSelectable(wednesday.toKotlinLocalDate()))
            assertFalse(holder.raceSelectable(wednesday.plusDays(1).toKotlinLocalDate()))
            assertTrue(holder.raceSelectable(race.toKotlinLocalDate()))

            assertEquals(wednesday.toKotlinLocalDate(), holder.state.value.startDate)
            assertEquals(race.toKotlinLocalDate(), holder.state.value.raceDate)
            waitForPreview()
            val state = holder.state.value
            assertEquals(emptyMap(), state.fieldErrors)
            assertEquals(wednesday, assertNotNull(state.preview, "${state.validation}").spec.startDate.toJavaLocalDate())
            session.close()
        }

    @Test
    fun `§0e a start chosen after the race date keeps the race date, which the race-date check reports`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()
            val race = assertNotNull(holder.state.value.raceDate)

            holder.setStartDate(race.plusDays(1))
            waitForPreview()

            assertEquals(race, holder.state.value.raceDate)
            assertNotNull(holder.state.value.fieldErrors[PlanRequestValidator.FIELD_RACE_DATE], "${holder.state.value.fieldErrors}")
            assertNull(holder.state.value.preview)
            session.close()
        }

    @Test
    fun `§0g AC 128 the weeks help counts full weeks, plus the days of a partial first week`() {
        val race = LocalDate.of(2027, 5, 22)

        fun help(start: LocalDate?) =
            GeneratorState(startDate = start?.toKotlinLocalDate(), raceDate = race.toKotlinLocalDate()).weeksHelp()
        assertEquals("11 weeks", help(LocalDate.of(2027, 3, 8)))
        assertEquals("11 weeks + 5 days", help(LocalDate.of(2027, 3, 3)))
        assertEquals("11 weeks + 3 days", help(LocalDate.of(2027, 3, 5)))
        assertEquals("11 weeks + 1 day", help(LocalDate.of(2027, 3, 7)))
        assertNull(help(race))
        assertNull(help(null))
        assertNull(GeneratorState(startDate = LocalDate.of(2027, 3, 8).toKotlinLocalDate()).weeksHelp())
    }

    @ParameterizedTest(name = "{0} to {1}: {2}")
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = [
            "2027-03-08 | 2027-03-13 | The race is in the start's week; plans run 6 to 30 weeks.",
            "2027-03-03 | 2027-03-06 | The race is in the start's week; plans run 6 to 30 weeks.",
            "2027-03-08 | 2027-03-20 | 2 weeks",
            "2027-03-03 | 2027-03-13 | 1 week + 5 days",
            "2027-03-07 | 2027-03-13 | 1 week + 1 day",
            "2027-03-05 | 2027-03-20 | 2 weeks + 3 days",
        ],
    )
    fun `§0g AC 128 short spans count in singular or plural and never show no full week`(
        start: String,
        race: String,
        expected: String,
    ) {
        assertEquals(
            expected,
            GeneratorState(
                startDate = LocalDate.parse(start).toKotlinLocalDate(),
                raceDate = LocalDate.parse(race).toKotlinLocalDate(),
            ).weeksHelp(),
        )
    }

    @Test
    fun `§0e AC 96 the race-date picker offers no date that makes a plan shorter than the validator takes`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            val wednesday = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.WEDNESDAY.toJavaDayOfWeek()))
            holder.setStartDate(wednesday.toKotlinLocalDate())
            val shortest = mondayOnOrBefore(wednesday).plusWeeks(PlanRequestValidator.PLAN_WEEKS.first - 1L)

            assertFalse(holder.raceSelectable(wednesday.plusDays(3).toKotlinLocalDate()))
            assertFalse(holder.raceSelectable(shortest.minusDays(1).toKotlinLocalDate()))
            assertTrue(holder.raceSelectable(shortest.toKotlinLocalDate()))
            assertEquals(PlanRequestValidator.PLAN_WEEKS.first, PlanRequestValidator.planWeeks(wednesday, shortest))
            val typed = DateInputState(null)
            assertNull(typed.type(wednesday.plusDays(3).toString(), holder::raceSelectable))
            assertEquals(UNAVAILABLE_DATE_MESSAGE, typed.error)
            session.close()
        }

    @Test
    fun `§0e without a race date Preview asks for one and builds nothing`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            holder.setName("Spring 10K")
            holder.setRaceDistance(TEN_K_M)
            holder.setCeilingIn("${PlanFixtures.GENEROUS_CEILING}", 1.0).join()

            waitForPreview()

            val state = holder.state.value
            assertNull(state.raceDate)
            assertEquals(
                PlanRequestValidator.RACE_DATE_MISSING,
                state.fieldErrors[PlanRequestValidator.FIELD_RACE_DATE],
                "${state.fieldErrors}",
            )
            assertNull(state.preview)
            assertNull(state.weeksHelp())
            session.close()
        }

    private fun run(
        id: String,
        daysAgo: Long,
        secPerMile: Double,
        race: Boolean = false,
        name: String? = null,
        heartRate: Double? = null,
    ): RunActivity {
        val miles = 5.0
        val time = (miles * secPerMile).toInt()
        val start = today.minusDays(daysAgo).atTime(7, 0)
        return RunActivity(
            id,
            start.toKotlinLocalDateTime(),
            "Run",
            miles * METERS_PER_MILE,
            time,
            time,
            race,
            null,
            name = name,
            averageHeartrate = heartRate,
        )
    }

    @Test
    fun `AC 113 the collapsed hard-efforts rows show likely races and workouts of any date`() {
        // A 25:00 5K: VDOT about 38, whose marathon-pace band is faster than 9:30 /mi.
        val anchor = AnchorCandidate(AnchorSource.RACE, today.minusDays(3).toKotlinLocalDate(), FIVE_K_M, 1500.0, "race")
        val recentEasy = run("recentEasy", daysAgo = 2, secPerMile = 660.0, name = "Easy 5 mi")
        val recentTempo = run("recentTempo", daysAgo = 5, secPerMile = 660.0, name = "Morning Tempo Run")
        val hot = run("hot", daysAgo = 30, secPerMile = 660.0, heartRate = 170.0)
        val oldRace = run("oldRace", daysAgo = 60, secPerMile = 660.0, race = true)
        val oldMarked = run("oldMarked", daysAgo = 70, secPerMile = 660.0, name = "Garland - Easy")
        val oldFast = run("oldFast", daysAgo = 80, secPerMile = 450.0)
        val olderEasy = run("olderEasy", daysAgo = 90, secPerMile = 700.0)
        val state =
            GeneratorState(
                today = today.toKotlinLocalDate(),
                recentRuns = listOf(recentEasy, recentTempo, hot, oldRace, oldMarked, oldFast, olderEasy),
                hardEffortIds = setOf("oldMarked"),
                selectedAnchor = anchor,
                thresholdHrFloor = 165.0,
            )

        assertEquals(HardEffortRows(listOf(recentTempo, hot, oldRace, oldMarked, oldFast), 2), state.hardEffortRows)
        // Without an anchor there is no marathon pace to be at, and without zones no threshold heart rate.
        assertEquals(
            HardEffortRows(listOf(recentTempo, oldRace, oldMarked), 4),
            state.copy(selectedAnchor = null, thresholdHrFloor = null).hardEffortRows,
        )
        // All likely efforts: nothing to reveal, so no expander.
        assertEquals(HardEffortRows(listOf(oldRace), 0), state.copy(recentRuns = listOf(oldRace)).hardEffortRows)
    }

    @Test
    fun `AC 113 the threshold heart-rate floor the list judges by is read from the athlete's Run sport settings`() =
        runTest {
            ownerActivities()
            bed.server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER",
                body =
                    """{"id":"$OWNER","sportSettings":[{"id":2,"types":["Run"],"hr_zones":[140,152,160,170],""" +
                        """"hr_zone_names":["Recovery","Aerobic","Tempo","SubThreshold"]}]}""",
            )
            val (session, holder) = holder()

            holder.load().join()

            assertEquals(161.0, holder.state.value.thresholdHrFloor)
            session.close()
        }

    @Test
    fun `a coached athlete's ticked time trial that intervals icu typed all recovery becomes their anchor (user report 2026-12-05)`() =
        runTest {
            ownerActivities()
            val day = today.minusDays(49)
            bed.server.onJson(HttpMethod.Get, "/athlete/$COACHED/training-plan", body = """{"timezone":"UTC"}""")
            bed.server.onJson(
                HttpMethod.Get,
                "/athlete/$COACHED/activities",
                body =
                    """[{"id":"tt","name":"5K Time Trial (target ~34:29)","start_date_local":"${day}T07:00:00","type":"Run",""" +
                        """"distance":4989.0,"moving_time":2004,"elapsed_time":2004}]""",
            )
            // Every lap slower than the athlete's threshold setting, so intervals.icu typed each one RECOVERY.
            bed.server.onJson(
                HttpMethod.Get,
                "/athlete/$COACHED/activities/.+",
                body =
                    """[{"id":"tt","icu_intervals":[{"type":"RECOVERY","elapsed_time":650,"distance":1609.3},""" +
                        """{"type":"RECOVERY","elapsed_time":645,"distance":1609.3},""" +
                        """{"type":"RECOVERY","elapsed_time":640,"distance":1609.3},""" +
                        """{"type":"RECOVERY","elapsed_time":69,"distance":161.1}]}]""",
            )
            bed.server.onJson(HttpMethod.Get, "/athlete/$COACHED/events", body = "[]")
            val (session, holder) = holder()
            holder.load().join()
            session.select(COACHED)
            testScheduler.runCurrent()
            assertEquals(listOf("tt"), holder.reloaded().recentRuns.map { it.id })

            holder.toggleHardEffort("tt").join()

            val anchor = AnchorCandidate(AnchorSource.HARD_EFFORT, day.toKotlinLocalDate(), 4989.0, 2004.0, "tt")
            val stored = bed.store.load().settings(COACHED)
            assertEquals(setOf("tt"), stored.hardEffortActivityIds)
            assertEquals(listOf(anchor), holder.state.value.candidates)
            assertEquals(anchor, holder.state.value.selectedAnchor)
            session.close()
        }

    @Test
    fun `AC 114 a burst of edits previews once, 400 ms after the last, with the blank ceiling's default`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            val previews = mutableListOf<GeneratedPlan>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                holder.state
                    .mapNotNull { it.preview }
                    .distinctUntilChanged { a, b -> a === b }
                    .collect { previews += it }
            }
            val start = PlanRequestValidator.defaultStartDate(today)

            holder.setName("Spring 10K")
            testScheduler.advanceTimeBy(EDIT_GAP_MS)
            holder.setRaceDate(
                start.plusWeeks(11).with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY.toJavaDayOfWeek())).toKotlinLocalDate(),
            )
            testScheduler.advanceTimeBy(EDIT_GAP_MS)
            holder.setRaceDistance(TEN_K_M)
            testScheduler.advanceTimeBy(SharedGeneratorHolder.AUTO_PREVIEW_DELAY_MS - 1)
            testScheduler.runCurrent()

            // The first edit's preview would have been due by now; each edit cancelled the one before.
            assertNull(holder.state.value.preview)
            testScheduler.advanceTimeBy(2)
            testScheduler.runCurrent()
            val plan = assertNotNull(holder.state.value.preview, "${holder.state.value.fieldErrors}")
            assertEquals(PlanGenerator.safeRampPeak(plan.spec), plan.spec.volumeCeiling)
            testScheduler.advanceTimeBy(10 * SharedGeneratorHolder.AUTO_PREVIEW_DELAY_MS)
            testScheduler.runCurrent()
            assertEquals(1, previews.size)
            session.close()
        }

    @Test
    fun `AC 114 an invalid form previews nothing and says inline what it lacks, with no Preview button to press`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()

            holder.setRaceDistance(TEN_K_M)
            waitForPreview()

            assertNull(holder.state.value.preview)
            assertEquals(
                mapOf(
                    PlanRequestValidator.FIELD_RACE_DATE to PlanRequestValidator.RACE_DATE_MISSING,
                    SharedGeneratorHolder.FIELD_NAME to "Enter a plan name.",
                ),
                holder.state.value.fieldErrors,
            )
            holder.fillValidForm()
            holder.setCeilingIn("abc", 1.0)
            waitForPreview()
            val state = holder.state.value
            assertNull(state.preview)
            assertEquals(setOf(PlanRequestValidator.FIELD_VOLUME_CEILING), state.fieldErrors.keys)
            session.close()
        }

    @Test
    fun `a fresh form shows no errors until a field is left, and Create, which takes a press while one has an error, shows them all`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            waitForPreview()

            val fresh = holder.state.value
            assertEquals(setOf(PlanRequestValidator.FIELD_RACE_DATE, SharedGeneratorHolder.FIELD_NAME), fresh.fieldErrors.keys)
            assertEquals(emptyMap(), fresh.shownErrors)
            // Nothing can be written yet, but the buttons take a press, so Create is never a silent dead end.
            assertFalse(fresh.canWrite)
            assertTrue(fresh.createPressable)

            holder.leave(SharedGeneratorHolder.FIELD_NAME)
            assertEquals(mapOf(SharedGeneratorHolder.FIELD_NAME to "Enter a plan name."), holder.state.value.shownErrors)

            holder.createAndApply().join()
            val submitted = holder.state.value
            assertTrue(submitted.formErrors.submitted)
            assertEquals(submitted.fieldErrors, submitted.shownErrors)
            assertEquals(PlanRequestValidator.RACE_DATE_MISSING, submitted.shownErrors[PlanRequestValidator.FIELD_RACE_DATE])
            assertNull(submitted.replacePrompt)
            assertTrue(bed.server.writes().isEmpty())
            session.close()
        }

    @ParameterizedTest
    @EnumSource(PickerSetter::class)
    fun `each picker, stepper and toggle counts its field as left as soon as it is set`(setter: PickerSetter) =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            assertEquals(emptySet(), holder.state.value.formErrors.left)

            setter.set(holder, today)

            assertEquals(setter.fields, holder.state.value.formErrors.left)
            session.close()
        }

    @Test
    fun `a run pattern toggled to more runs than days shows its runs error as soon as it is set`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            holder.setRaceDate(PlanRequestValidator.defaultStartDate(today).plusWeeks(12).toKotlinLocalDate())
            DayOfWeek.entries.filter { it !in holder.state.value.unavailableDays }.forEach(holder::toggleUnavailableDay)
            waitForPreview()
            assertNotNull(holder.state.value.shownErrors[PlanRequestValidator.FIELD_RUNS_PER_WEEK])
            session.close()
        }

    @Test
    fun `the plan name fills in from the race and the start until the user edits it`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            assertEquals("", holder.state.value.name)

            val race =
                PlanRequestValidator
                    .defaultStartDate(
                        today,
                    ).plusWeeks(12)
                    .with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY.toJavaDayOfWeek()))
            holder.setRaceDistance(HALF_MARATHON_M)
            holder.setRaceDate(race.toKotlinLocalDate())
            val month = race.toKotlinLocalDate().format(Dates.shortMonthYear)
            assertEquals("Half marathon · $month", holder.state.value.name)
            assertTrue(holder.state.value.autoNamed && Prefill.NAME in holder.state.value.prefilled)
            holder.setRaceDistance(TEN_K_M)
            assertEquals("10K · $month", holder.state.value.name)

            holder.setPlanType(PlanType.BASE)
            val start = assertNotNull(holder.state.value.startDate).format(Dates.shortMonthYear)
            assertEquals("Base building · $start", holder.state.value.name)

            holder.setName("My base")
            holder.setPlanType(PlanType.RACE)
            assertEquals("My base", holder.state.value.name)
            assertFalse(Prefill.NAME in holder.state.value.prefilled)

            // A name the user cleared stays blank, whatever they set next.
            holder.setName("")
            holder.setRaceDate(race.plusWeeks(1).toKotlinLocalDate())
            assertEquals("", holder.state.value.name)
            session.close()
        }

    @Test
    fun `switching to a plan type that names itself never shows the blank name's error, and a cleared left name shows it at once`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            waitForPreview()
            assertEquals("", holder.state.value.name)
            assertNotNull(holder.state.value.fieldErrors[SharedGeneratorHolder.FIELD_NAME], "a Race plan with no race date has no name")

            holder.setPlanType(PlanType.BASE)
            assertTrue(
                holder.state.value.name
                    .isNotBlank(),
            )
            assertNull(holder.state.value.shownErrors[SharedGeneratorHolder.FIELD_NAME], "no error between the switch and the next preview")

            holder.setName("")
            holder.leave(SharedGeneratorHolder.FIELD_NAME)
            assertNotNull(holder.state.value.shownErrors[SharedGeneratorHolder.FIELD_NAME])
            session.close()
        }

    @Test
    fun `an auto name is withdrawn when its date is, and an upcoming calendar race's name replaces it`() =
        runTest {
            ownerActivities()
            // The first load reads no calendar race; the next one reads this one.
            val race =
                PlanRequestValidator
                    .defaultStartDate(
                        today,
                    ).plusWeeks(10)
                    .with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY.toJavaDayOfWeek()))
            bed.server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body = """[${GeneratorTestbed.event(
                    1,
                    "RACE_A",
                    race,
                    name = "City 10K",
                    extra = ""","type":"Run","distance":10000.0""",
                )}]""",
            )
            val (session, holder) = holder()
            holder.load().join()
            holder.setPlanType(PlanType.BASE)
            assertTrue(
                holder.state.value.name
                    .startsWith("Base building · "),
            )

            // Back to a Race plan with no race date: there is no month to name it by.
            holder.setPlanType(PlanType.RACE)
            assertEquals("", holder.state.value.name)
            assertFalse(Prefill.NAME in holder.state.value.prefilled)

            holder.setPlanType(PlanType.BASE)
            holder.load().join()
            assertEquals("City 10K", holder.state.value.name)
            assertTrue(Prefill.NAME in holder.state.value.prefilled)
            session.close()
        }

    @Test
    fun `a coached athlete's default plan name leads with their first name and takes the first number free in the library`() =
        runTest {
            ownerActivities()
            coachedActivities()
            bed.server.onJson(HttpMethod.Get, "/athlete/$COACHED", body = """{"id":"$COACHED","name":"Sam Taylor"}""")
            val race =
                PlanRequestValidator
                    .defaultStartDate(
                        today,
                    ).plusWeeks(12)
                    .with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY.toJavaDayOfWeek()))
            val month = race.toKotlinLocalDate().format(Dates.shortMonthYear)
            bed.server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/folders",
                body = """[{"id":1,"name":"Half marathon · $month"},{"id":2,"name":"Sam · Half marathon · $month"}]""",
            )
            val (session, holder) = holder()
            holder.load().join()
            holder.setRaceDistance(HALF_MARATHON_M)
            holder.setRaceDate(race.toKotlinLocalDate())
            assertEquals("Half marathon · $month (2)", holder.state.value.name, "the owner's own plan, numbered")

            session.select(COACHED)
            testScheduler.runCurrent()
            holder.load().join()
            holder.setRaceDistance(HALF_MARATHON_M)
            holder.setRaceDate(race.toKotlinLocalDate())
            assertEquals("Sam · Half marathon · $month (2)", holder.state.value.name)
            assertTrue(holder.state.value.autoNamed && Prefill.NAME in holder.state.value.prefilled)
            session.close()
        }

    @Test
    fun `AC 115 the peek starts on the first week, a bar selects another, and the checks list passes and fails`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()
            waitForPreview()

            val atDefault = holder.state.value
            assertNotNull(atDefault.preview)
            assertEquals(0, atDefault.selectedWeek)
            // The default ceiling is the safe-ramp peak, and a generated plan raises no plan-shape rule.
            assertTrue(atDefault.checks.size > 1 && atDefault.checks.all { it.passed }, "${atDefault.checks}")
            holder.selectWeek(3)
            assertEquals(3, holder.state.value.selectedWeek)

            holder.setCeilingIn("40", METERS_PER_MILE).join()
            waitForPreview()
            val above = holder.state.value
            val (safeBuild, cap) = above.checks
            assertFalse(safeBuild.passed)
            // QA-26: the preview's notice says why, once; the Checks row only fails.
            assertNotNull(above.warning)
            assertEquals("", safeBuild.detail)
            // The typed ceiling is above 1.5 × history, but this short plan cannot reach that cap; only the safe-build
            // notice applies, and the Checks row agrees with the plan's actual peak.
            assertTrue(cap.passed, cap.detail)
            assertEquals("", cap.detail)
            assertNull(NewTerritory.warning(assertNotNull(above.preview)))
            assertTrue(above.checks.drop(2).all { it.passed }, "${above.checks}")
            assertEquals(3, above.selectedWeek)
            session.close()
        }

    @Test
    fun `AC 115 the new-territory hold check fails on its first short-held level`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()
            waitForPreview()

            val valid = holder.state.value
            assertTrue(valid.checks[2].passed, "${valid.checks}")
            val plan = assertNotNull(valid.preview)
            val peakWeek = assertNotNull(NewTerritory.peakWeek(plan.spec))
            val firstAbove = peakWeek + ProgressionRule.volumeStep(plan.spec.method.volumeUnit)
            val nextAbove = firstAbove + ProgressionRule.volumeStep(plan.spec.method.volumeUnit)
            val shortHeld =
                plan.copy(
                    intent =
                        plan.intent.copy(
                            levels =
                                WeekLevels(
                                    plan.spec.currentVolume,
                                    List(plan.spec.fullWeeks) { week -> if (week < 2) firstAbove else nextAbove },
                                ),
                        ),
                )

            val hold = checkRows(shortHeld, valid.warning, today.toKotlinLocalDate())[2]

            assertFalse(hold.passed)
            assertEquals(
                "Week 3 rises before its level above your biggest week is held ${ProgressionRule.BUILD_HOLD_WEEKS} weeks.",
                hold.detail,
            )
            session.close()
        }

    @Test
    fun `the cap check passes when a typed ceiling is above the cap but the built peak is below it`() {
        val mile = METERS_PER_MILE
        val request =
            PlanFixtures
                .request(
                    DanielsMethod(),
                    weeks = 8,
                    runsPerWeek = 4,
                    ceiling = 30.0 * mile,
                    currentVolume = 15.0 * mile,
                    recentLongestRun = 6.0 * mile,
                ).withBasis { copy(peakWeek = 18.0 * mile) }
        val plan = PlanFixtures.generate(request)
        val safePeak = PlanGenerator.safeRampPeak(plan.spec)
        val warning = PlanRequestValidator.safeBuildWarning(plan, safePeak)
        val capRow = checkRows(plan, warning, PlanFixtures.TODAY.toKotlinLocalDate())[1]

        assertTrue(plan.spec.volumeCeiling > 1.5 * 18.0 * mile)
        assertTrue(safePeak < 1.5 * 18.0 * mile)
        assertNotNull(warning, "This ceiling also exceeds the safe-ramp peak.")
        assertTrue(capRow.passed, capRow.detail)
        assertEquals("", capRow.detail)
    }

    @Test
    fun `AC 114 a blank plan name still previews on its own, says so under the field and blocks only Create`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()
            holder.setName("  ")
            waitForPreview()

            val state = holder.state.value
            assertNotNull(state.preview, "${state.fieldErrors}")
            assertEquals(mapOf(SharedGeneratorHolder.FIELD_NAME to "Enter a plan name."), state.fieldErrors)
            assertFalse(state.canWrite)
            holder.createOnly().join()
            holder.createAndApply().join()
            assertTrue(bed.server.writes().isEmpty())
            assertNull(holder.state.value.result)

            holder.setName("Spring 10K")
            waitForPreview()
            assertEquals(emptyMap(), holder.state.value.fieldErrors)
            assertTrue(holder.state.value.canWrite)
            session.close()
        }

    @ParameterizedTest
    @EnumSource(MethodId::class)
    fun `AC 115 at the default ceiling every check passes, the safe build and each rule that holds for the method`(method: MethodId) =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            holder.setMethod(method)
            holder.fillValidForm()
            waitForPreview()

            val checks = holder.state.value.checks
            assertNotNull(holder.state.value.preview, "${holder.state.value.fieldErrors}")
            val intent = assertNotNull(holder.state.value.preview).intent
            val rules = Rule.entries.filter { it.checks(method, PlanType.RACE) }.map { checkNotNull(it.checkName(intent)) }
            val newTerritory =
                listOf(
                    "Plan peak within 1.5 × your biggest week of the past year",
                    "Each level above your biggest week of the past year held 4 weeks",
                )
            assertEquals(listOf("Reaches the ceiling at the safe build rate") + newTerritory + rules, checks.map { it.name })
            // Rule 9's row, the single-run spike guard, is one of the rules.
            assertEquals(if (method == MethodId.DANIELS) 10 else 8, checks.size)
            // The form's 10K tapers in race week alone, so it peaks the week before.
            if (method == MethodId.DANIELS) {
                assertTrue("Volume peaks 1 week out, then falls every week" in checks.map { it.name }, "$checks")
            }
            assertTrue(checks.all { it.passed && it.detail.isEmpty() }, "$checks")
            session.close()
        }

    @Test
    fun `AC 115 a race date that shortens the plan moves the selected week back onto its last week`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()
            waitForPreview()
            val weeks = assertNotNull(holder.state.value.preview).spec.weeks
            holder.selectWeek(weeks - 1)

            val start = PlanRequestValidator.defaultStartDate(today)
            holder.setRaceDate(
                start.plusWeeks(8).with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY.toJavaDayOfWeek())).toKotlinLocalDate(),
            )
            waitForPreview()

            val shorter = assertNotNull(holder.state.value.preview)
            assertTrue(shorter.spec.weeks < weeks, "${shorter.spec.weeks} of $weeks")
            assertEquals(shorter.spec.weeks - 1, holder.state.value.selectedWeek)
            session.close()
        }

    /** [metres] as the domain's reasons show a distance volume. */

    private companion object {
        const val APPLIED_ID = 55L
        const val SETTLE_ROUNDS = 100
        const val SETTLE_STEP_MS = 20L
        const val FOLDER_ID = 4200L
        const val OTHER_ID = 56L
        const val WORKOUT_ID_BASE = 9000L
        const val COMPLETED_WEEKS = 4
        const val RECORD_PEAK_M = 20000.0
        const val EASY_SEC_PER_MILE = 540.0
        const val EDIT_GAP_MS = 100L
    }
}
