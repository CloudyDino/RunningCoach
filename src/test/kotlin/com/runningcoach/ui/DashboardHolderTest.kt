package com.runningcoach.ui

import com.runningcoach.app.AppEvent
import com.runningcoach.app.AppEvents
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.FitnessAnchorRecord
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.MovedEventRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.PlanPhaseName.BASE
import com.runningcoach.domain.PlanPhaseName.BUILD
import com.runningcoach.domain.PlanPhaseName.PEAK
import com.runningcoach.domain.PlanPhaseName.TAPER
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.Zone
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinYearMonth
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DashboardHolderTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val clock = Clock.fixed(Instant.parse("2027-03-03T12:00:00Z"), ZoneOffset.UTC)
    private val today = LocalDate.of(2027, 3, 3)

    @Test
    fun `folder read failure retains the matching record and its moved workout mapping`() =
        runTest {
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/training-plan",
                body = """{"training_plan_id":7,"training_plan_start_date":"2027-03-01"}""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/folders", HttpStatusCode.Forbidden, "{}")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = "[${workoutJson(71, 1, 8000)}]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body = """[{"id":501,"category":"WORKOUT","start_date_local":"2027-03-02T00:00:00","name":"Easy"}]""",
            )
            val record =
                PlanRecord(
                    folderId = 7,
                    ownerId = OWNER,
                    athleteId = OWNER,
                    method = MethodId.SINGLES.name,
                    movedEvents = mapOf(501L to MovedEventRecord(71, OWNER)),
                )
            PreferencesStore(dir.resolve("preferences.json")).save(AppPreferences(plans = mapOf("7" to record)))
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)
            holder.refresh().join()

            assertFalse(holder.state.value.localRecordMissing)
            assertNull(holder.state.value.ceilingM)
            assertEquals(
                8000.0,
                holder.state.value.plan
                    ?.thisWeek
                    ?.single()
                    ?.plannedDistanceM,
            )
            session.close()
        }

    private fun session(
        vararg coached: String,
        clock: Clock = this.clock,
    ) = AthleteSession(
        testClient(server),
        OWNER,
        listOf(OWNER, *coached),
        AppServices({ server.engine }, InMemorySecretStore(), PreferencesStore(dir.resolve("preferences.json")), clock, {}, {}),
    )

    @Test
    fun `OAuth load errors distinguish revoked sign in and coached athlete opt in`() =
        runTest {
            val services =
                AppServices({ server.engine }, InMemorySecretStore(), PreferencesStore(dir.resolve("preferences.json")), clock, {}, {})
            val client = IntervalsClient(server.engine, ApiCredentials("synthetic-token", true), IntervalsClient.BASE_URL, {}, {})
            val session = AthleteSession(client, OWNER, listOf(OWNER, COACHED), services) { if (it == COACHED) "Alex" else it }
            server.onJson(HttpMethod.Get, "/athlete/$COACHED/training-plan", HttpStatusCode.Forbidden, "{}")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", HttpStatusCode.Unauthorized, "{}")
            session.select(COACHED)
            val holder = DashboardHolder(session, backgroundScope)
            holder.refresh().join()
            assertEquals(
                "Alex hasn't allowed apps used by their coach to see their data. They can turn it on in intervals.icu Settings → Apps.",
                holder.state.value.error,
            )
            session.select(OWNER)
            yield()
            holder.refresh().join()
            assertEquals(
                "Your sign-in expired or was revoked. Disconnect in Settings → Account, then sign in again.",
                holder.state.value.error,
            )
            assertFalse(
                loadErrorText(
                    com.runningcoach.data.IntervalsApiException("GET", "/athlete/$OWNER/folders", 403, ""),
                    session,
                ).contains("API key"),
            )
            session.close()
        }

    @Test
    fun `QA-18 near the coach's midnight the dashboard reads the athlete's own today and shows their morning run`() =
        runTest {
            // The computer is in Chicago at 23:30 on Fri 5 Mar; the athlete is in London, already Sat 6 Mar 05:30.
            val chicago = Clock.fixed(Instant.parse("2027-03-06T05:30:00Z"), java.time.ZoneId.of("America/Chicago"))
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"timezone":"Europe/London"}""")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities",
                body = """[{"id":"dawn","start_date_local":"2027-03-06T05:00:00","type":"Run","distance":6400}]""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            val session = session(clock = chicago)
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            assertEquals(LocalDate.of(2027, 3, 6).toKotlinLocalDate(), holder.state.value.today)
            assertEquals(
                listOf("dawn"),
                holder.state.value.recent
                    .map { it.id },
            )
            session.close()
        }

    @Test
    fun `AC 78 the dashboard queries today minus 12 weeks through today and lists activities newest first`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = "{}")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities",
                body =
                    """
                    [{"id":"a1","start_date_local":"2027-02-10T07:00:00","type":"Run","distance":8000},
                     {"id":"a3","start_date_local":"2027-03-02T18:00:00","type":"Run","distance":5000},
                     {"id":"a2","start_date_local":"2027-03-02T07:00:00","type":"Run","distance":6000}]
                    """.trimIndent(),
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            val query = server.requests.last { it.path == "/athlete/$OWNER/activities" }.query
            assertEquals(today.minusWeeks(12).toString(), query["oldest"])
            assertEquals("2026-12-09", query["oldest"])
            assertEquals(today.toString(), query["newest"])
            val state = holder.state.value
            assertNull(state.error)
            assertEquals(listOf("a3", "a2", "a1"), state.recent.map { it.id })
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `recent runs and weekly volume leave out Strava stubs and typed activities that are not runs (user report 2026-12-05)`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = "{}")
            // intervals.icu shares a Strava import as a stub: its id, start, source and a note, no type, name or figures.
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities",
                body =
                    """
                    [{"id":"s2","start_date_local":"2027-03-01T18:00:00","source":"STRAVA","_note":"STRAVA activities are not available via the API"},
                     {"id":"y1","start_date_local":"2027-03-01T07:00:00","type":"Yoga","name":"Yoga","moving_time":1800},
                     {"id":"s1","start_date_local":"2027-02-28T18:00:00","source":"STRAVA","_note":"STRAVA activities are not available via the API"},
                     {"id":"w1","start_date_local":"2027-02-27T09:00:00","type":"Walk","name":"Walking","distance":3000,"moving_time":2100},
                     {"id":"g1","start_date_local":"2027-02-26T18:00:00","type":"WeightTraining","name":"Back & Shoulders","moving_time":2700},
                     {"id":"t1","start_date_local":"2027-02-25T07:00:00","type":"TrailRun","distance":9000,"moving_time":3600},
                     {"id":"v1","start_date_local":"2027-02-24T07:00:00","type":"VirtualRun","distance":5000,"moving_time":1500},
                     {"id":"r1","start_date_local":"2027-02-23T07:00:00","type":"Run","distance":8000,"moving_time":2400}]
                    """.trimIndent(),
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            val state = holder.state.value
            assertNull(state.error)
            assertEquals(listOf("t1", "v1", "r1"), state.recent.map { it.id })
            val week = state.weeks.single { it.weekStart.toJavaLocalDate() == LocalDate.of(2027, 2, 22) }
            assertEquals(Pair(22000.0, 3), week.distanceM to week.runCount)
            assertEquals(0, state.weeks.single { it.weekStart.toJavaLocalDate() == LocalDate.of(2027, 3, 1) }.runCount)
            session.close()
        }

    @Test
    fun `a failed reload after an athlete switch shows none of the previous athlete's data`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = "{}")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities",
                body = """[{"id":"a1","start_date_local":"2027-03-02T07:00:00","type":"Run","distance":5000}]""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$COACHED/training-plan", HttpStatusCode.Forbidden, "{}")
            val session = session(COACHED)
            val holder = DashboardHolder(session, backgroundScope)
            holder.refresh().join()
            assertEquals(
                listOf("a1"),
                holder.state.value.recent
                    .map { it.id },
            )

            session.select(COACHED)
            val failed = holder.state.first { it.error != null }

            assertTrue(failed.recent.isEmpty())
            assertTrue(failed.weeks.isEmpty())
            assertTrue(failed.wellness.isEmpty())
            assertNull(failed.fitness)
            session.close()
        }

    @Test
    fun `the Fitness card reads wellness through two weeks after the athlete's today, in the same read as the tiles`() =
        runTest {
            // The computer is in Chicago on Fri 5 Mar; the athlete is in London, already Sat 6 Mar.
            val chicago = Clock.fixed(Instant.parse("2027-03-06T05:30:00Z"), java.time.ZoneId.of("America/Chicago"))
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"timezone":"Europe/London"}""")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/wellness",
                body =
                    """
                    [{"id":"2027-01-22","ctl":30.0,"atl":31.0},
                     {"id":"2027-01-23","ctl":31.0,"atl":32.0},
                     {"id":"2027-03-05","ctl":44.0,"atl":50.0,"hrv":61},
                     {"id":"2027-03-06","ctl":45.4,"atl":52.6,"rampRate":3.2,"hrv":58},
                     {"id":"2027-03-07","ctl":45.0,"atl":49.0,"restingHR":47},
                     {"id":"2027-03-20","ctl":46.0,"atl":41.0}]
                    """.trimIndent(),
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            val session = session(clock = chicago)
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            val reads = server.requests.filter { it.path == "/athlete/$OWNER/wellness" }
            assertEquals(1, reads.size)
            assertEquals("2026-12-12", reads.single().query["oldest"])
            assertEquals("2027-03-20", reads.single().query["newest"])
            val state = holder.state.value
            val fitness = assertNotNull(state.fitness)
            val sat = LocalDate.of(2027, 3, 6)
            assertEquals(
                listOf(
                    LocalDate.of(2027, 1, 23).toKotlinLocalDate(),
                    LocalDate.of(2027, 3, 5).toKotlinLocalDate(),
                    sat.toKotlinLocalDate(),
                ),
                fitness.past.map {
                    it.date
                },
            )
            assertEquals(
                listOf(
                    LocalDate.of(2027, 3, 7).toKotlinLocalDate(),
                    LocalDate.of(2027, 3, 20).toKotlinLocalDate(),
                ),
                fitness.projected.map {
                    it.date
                },
            )
            assertEquals(sat.toKotlinLocalDate(), fitness.current?.date)
            // The tiles and readiness stop at today, whatever intervals.icu holds after it.
            assertEquals(sat.toKotlinLocalDate(), state.wellness.flatMap { it.points }.maxOf { it.first })
            assertTrue(state.wellness.none { it.field == "restingHR" })
            session.close()
        }

    @Test
    fun `a wellness read that fails leaves no fitness, and the card says it could not be read`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = "{}")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", HttpStatusCode.Forbidden, "{}")
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            val state = holder.state.value
            assertNotNull(state.error)
            assertNull(state.fitness)
            assertEquals("Fitness could not be read from intervals.icu.", fitnessEmptyText(state))
            session.close()
        }

    @Test
    fun `an AppEvent reads the fitness again instead of a finished-write tick`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = "{}")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = """[{"id":"$today","ctl":40.0,"atl":44.0}]""")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = """[{"id":"$today","ctl":41.0,"atl":47.0}]""")
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)
            val events = AppEvents()
            events.followShared({ _, _ -> }, {}, {}) { holder.refresh() }
            holder.state.first { it.fitness?.current?.fitness == 40.0 && !it.loading }

            session.writes.runOrBusy(OWNER, "busy") { "wrote" }
            events.emit(AppEvent.PlanWritten)

            val reloaded = holder.state.first { it.fitness?.current?.fitness == 41.0 }
            assertEquals(-6.0, reloaded.fitness?.current?.form)
            session.close()
        }

    @Test
    fun `the dashboard reads the applied plan around today for this week, the next days and the planned weeks`() =
        runTest {
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/training-plan",
                body = """{"training_plan_id":7,"training_plan":{"id":7,"name":"Synthetic plan"}}""",
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities",
                body = """[{"id":"a1","start_date_local":"2027-03-02T07:00:00","type":"Run","distance":8000,"paired_event_id":501}]""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/workouts",
                body =
                    """[{"id":71,"folder_id":7,"day":0,"name":"Easy","workout_doc":{"steps":""" +
                        """[{"text":"easy","distance":8000,"pace":{"start":530,"end":580,"units":"secs/mi"}}]}}]""",
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body =
                    """
                    [{"id":501,"category":"WORKOUT","start_date_local":"2027-03-02T00:00:00","name":"Easy","plan_workout_id":71},
                     {"id":502,"category":"WORKOUT","start_date_local":"2027-03-04T00:00:00","name":"Easy","plan_workout_id":71},
                     {"id":503,"category":"WORKOUT","start_date_local":"2027-03-09T00:00:00","name":"Easy","plan_workout_id":71}]
                    """.trimIndent(),
            )
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            val state = holder.state.value
            assertNull(state.error)
            val plan = assertNotNull(state.plan)
            assertEquals("Synthetic plan", plan.planName)
            assertEquals(2, weekProgress(plan.thisWeek, today.toKotlinLocalDate(), 0).planned)
            assertEquals(1, weekProgress(plan.thisWeek, today.toKotlinLocalDate(), 0).done)
            assertEquals(
                listOf(
                    LocalDate.of(2027, 3, 4).toKotlinLocalDate(),
                    LocalDate.of(2027, 3, 9).toKotlinLocalDate(),
                ),
                plan.upcoming.map {
                    it.date
                },
            )
            assertEquals(LocalDate.of(2027, 3, 8).toKotlinLocalDate() to 8000.0, plan.plannedWeeks.first())
            assertEquals(PLANNED_WEEKS_AHEAD, plan.plannedWeeks.size)
            assertEquals(PaceBand(530.0, 580.0), plan.paces[Zone.E])
            val events = server.requests.last { it.path == "/athlete/$OWNER/events" }.query
            // A year before this week's Monday, so a span begun earlier is seen.
            assertEquals("2026-03-01", events["oldest"])
            assertEquals("2027-04-04", events["newest"])
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `COR-2 a replaced plan's workouts missed while sick are excused alike on the Dashboard, the switcher and the calendar`() =
        runTest {
            // QA-19's case: a realign replaced plan 5 with plan 7 on Wed 3 Mar; plan 5's Mon and Tue workouts fell on sick
            // days and were not run. Plan 7's own Mon workout, missed while sick too, is missed; its Thu one is to come.
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/training-plan",
                body =
                    """{"training_plan_id":7,"training_plan_start_date":"2027-03-01",""" +
                        """"training_plan":{"id":7,"name":"Synthetic plan"}}""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = "[${workoutJson(70, 0, 8000)},${workoutJson(71, 3, 8000)}]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body =
                    """
                    [{"id":800,"category":"SICK","start_date_local":"2027-03-01T00:00:00","end_date_local":"2027-03-03T00:00:00","name":"Flu"},
                     {"id":801,"category":"WORKOUT","start_date_local":"2027-03-01T00:00:00","name":"Easy","plan_folder_id":5,"plan_workout_id":51},
                     {"id":802,"category":"WORKOUT","start_date_local":"2027-03-02T00:00:00","name":"Easy","plan_folder_id":5,"plan_workout_id":52},
                     {"id":803,"category":"WORKOUT","start_date_local":"2027-03-04T00:00:00","name":"Easy","plan_folder_id":7,"plan_workout_id":71},
                     {"id":804,"category":"WORKOUT","start_date_local":"2027-03-01T00:00:00","name":"Easy","plan_folder_id":7,"plan_workout_id":70}]
                    """.trimIndent(),
            )
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)
            val switcher = athleteSummaries(session, backgroundScope, MutableStateFlow(emptyMap()), {})

            holder.refresh().join()
            switcher.load().join()

            val plan = assertNotNull(holder.state.value.plan)
            val dashboard = weekProgress(plan.thisWeek, today.toKotlinLocalDate(), 0)
            assertEquals(
                mapOf(801L to EntryState.EXCUSED, 802L to EntryState.EXCUSED, 803L to EntryState.PLANNED, 804L to EntryState.MISSED),
                plan.thisWeek.mapNotNull { e -> e.event?.takeIf { it.category == "WORKOUT" }?.let { it.id to e.state } }.toMap(),
            )
            assertEquals(2 to 1, dashboard.planned to dashboard.missed)
            assertEquals("Missed 1 of 2 · 0 done", dashboard.switcherSubtitle())
            assertEquals(
                "Missed 1 of 2 · 0 done",
                switcher.summaries
                    .first { OWNER in it }
                    .getValue(OWNER)
                    .subtitle,
            )
            val week =
                MonthGrid
                    .build(
                        YearMonth.of(2027, 3).toKotlinYearMonth(),
                        session.reads.events(LocalDate.of(2027, 3, 1).toKotlinLocalDate(), LocalDate.of(2027, 3, 7).toKotlinLocalDate()),
                        emptyList(),
                        session.folderWorkouts(7).associateBy { it.id },
                        today.toKotlinLocalDate(),
                    ).single { it.monday == LocalDate.of(2027, 3, 1).toKotlinLocalDate() }
            assertEquals(dashboard.planned to dashboard.missed, week.planned to week.missed)
            session.close()
        }

    @Test
    fun `move C COR-7 events whose plan link a move dropped keep their workout's volume and pairing through the record's map`() =
        runTest {
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/training-plan",
                body =
                    """{"training_plan_id":7,"training_plan_start_date":"2027-03-01",""" +
                        """"training_plan":{"id":7,"name":"Synthetic plan"}}""",
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities",
                body = """[{"id":"a1","start_date_local":"2027-03-02T07:00:00","type":"Run","distance":8000,"paired_event_id":501}]""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = "[${workoutJson(71, 1, 8000)}]")
            // Every event's link was dropped by a move; the plan's record maps each to workout 71.
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body =
                    """
                    [{"id":501,"category":"WORKOUT","start_date_local":"2027-03-02T00:00:00","name":"Easy"},
                     {"id":502,"category":"WORKOUT","start_date_local":"2027-03-04T00:00:00","name":"Easy"},
                     {"id":503,"category":"WORKOUT","start_date_local":"2027-03-09T00:00:00","name":"Easy"}]
                    """.trimIndent(),
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/folders",
                body = """[{"id":7,"athlete_id":"$OWNER","name":"Synthetic plan","type":"PLAN"}]""",
            )
            val moved = listOf(501L, 502L, 503L).associateWith { MovedEventRecord(71, OWNER) }
            val record = PlanRecord(folderId = 7, ownerId = OWNER, athleteId = OWNER, method = MethodId.DANIELS.name, movedEvents = moved)
            PreferencesStore(dir.resolve("preferences.json")).save(AppPreferences(plans = mapOf("7" to record)))
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            val plan = assertNotNull(holder.state.value.plan)
            assertEquals(listOf(8000.0, 8000.0), plan.thisWeek.map { it.plannedDistanceM })
            assertEquals(LocalDate.of(2027, 3, 8).toKotlinLocalDate() to 8000.0, plan.plannedWeeks.first())
            assertEquals(setOf(LocalDate.of(2027, 3, 1).toKotlinLocalDate()), plan.weekSplits.keys)
            assertEquals(
                8000.0,
                plan.weekSplits.values
                    .single()
                    .matchedM,
            )
            session.close()
        }

    @Test
    fun `QA-1 a plan whose record says its paces were estimated from the easy runs marks its paces so`() =
        runTest {
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/training-plan",
                body =
                    """{"training_plan_id":7,"training_plan_start_date":"2027-03-01",""" +
                        """"training_plan":{"id":7,"name":"Synthetic plan"}}""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = "[${workoutJson(71, 1, 8000)}]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/folders",
                body = """[{"id":7,"athlete_id":"$OWNER","name":"Synthetic plan","type":"PLAN"}]""",
            )
            val record =
                PlanRecord(
                    folderId = 7,
                    ownerId = OWNER,
                    athleteId = OWNER,
                    method = MethodId.DANIELS.name,
                    requestedStartDate = "2027-03-10",
                )
            val prefs = PreferencesStore(dir.resolve("preferences.json"))
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            prefs.save(AppPreferences(plans = mapOf("7" to record)))
            holder.refresh().join()
            assertEquals(false, assertNotNull(holder.state.value.plan).pacesEstimated)
            prefs.save(AppPreferences(plans = mapOf("7" to record.copy(pacesEstimated = true))))
            holder.refresh().join()
            assertEquals(true, assertNotNull(holder.state.value.plan).pacesEstimated)
            val projected =
                FitnessAnchorRecord(
                    source = "RACE",
                    date = "2027-03-01",
                    distanceMeters = FIVE_K_M,
                    timeSeconds = Vdot.raceTimeSec(45.0, FIVE_K_M),
                    vdot = 45.0,
                    projected = true,
                )
            prefs.save(AppPreferences(plans = mapOf("7" to record.copy(fitnessAnchor = projected))))
            holder.refresh().join()
            assertTrue(assertNotNull(holder.state.value.plan).pacesProjected)
            assertEquals(
                LocalDate.of(2027, 3, 10).toKotlinLocalDate(),
                holder.state.value.plan
                    ?.pacesStartDate,
            )
            assertTrue(
                holder.state.value.plan
                    ?.pacesBeforeStart == true,
            )
            session.close()
        }

    @Test
    fun `a plan that cannot be read leaves the plan context empty without failing the dashboard`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":7}""")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", HttpStatusCode.Forbidden, "{}")
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            assertNull(holder.state.value.error)
            assertNull(holder.state.value.plan)
            assertTrue(holder.state.value.planUnavailable)
            assertEquals(LocalDate.of(2027, 3, 3).toKotlinLocalDate(), holder.state.value.today)
            session.close()
        }

    @Test
    fun `QA-17 with no plan applied and the calendar unreadable, Today says no plan is applied and nothing claims an update`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = "{}")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", HttpStatusCode.Forbidden, "{}")
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            val state = holder.state.value
            assertTrue(state.planUnavailable)
            assertTrue(state.noPlanApplied)
            assertEquals(TodayView.NO_PLAN, state.todayView)
            assertNull(state.loadedAt, "a load that could not read the calendar is not an update")
            session.close()
        }

    @Test
    fun `the distance ceiling override remains available when the plan events request fails`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":7}""")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/folders",
                body = """[{"id":7,"athlete_id":"$OWNER","name":"External plan","type":"PLAN"}]""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", HttpStatusCode.Forbidden, "{}")
            val prefs = PreferencesStore(dir.resolve("preferences.json"))
            prefs.save(AppPreferences(athletes = mapOf(OWNER to AthleteSettings(volumeCeilingMeters = 40000.0))))
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            assertNull(holder.state.value.plan)
            assertTrue(holder.state.value.planUnavailable)
            assertEquals(40000.0, holder.state.value.ceilingM)
            session.close()
        }

    @Test
    fun `with no plan applied the context is still read, says so, and counts only workouts as planned runs`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = "{}")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body =
                    """
                    [{"id":601,"category":"WORKOUT","start_date_local":"2027-03-04T00:00:00","name":"Hand-made tempo"},
                     {"id":602,"category":"NOTE","start_date_local":"2027-03-04T00:00:00","name":"Physio"},
                     {"id":603,"category":"SICK","start_date_local":"2027-03-02T00:00:00","name":"Cold"}]
                    """.trimIndent(),
            )
            PreferencesStore(dir.resolve("preferences.json")).save(
                AppPreferences(athletes = mapOf(OWNER to AthleteSettings(volumeCeilingMeters = 40000.0))),
            )
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            val state = holder.state.value
            assertFalse(state.planUnavailable)
            val plan = assertNotNull(state.plan)
            assertNull(plan.planId)
            assertEquals(1, weekProgress(plan.thisWeek, today.toKotlinLocalDate(), 0).planned)
            assertEquals(listOf(601L), plan.upcoming.map { it.event?.id })
            assertEquals(40000.0, state.ceilingM)
            // Yesterday's one-day SICK event no longer covers today.
            assertNull(plan.activeSpan)
            assertTrue(server.requests.none { it.path.endsWith("/workouts") })
            session.close()
        }

    @Test
    fun `an INJURED span covering today, begun before this week, leads the week line over a SICK one (§0b AC 39)`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = "{}")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            // The SICK span is listed first and began first; of the two INJURED spans the later one to start leads.
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body =
                    """
                    [{"id":702,"category":"SICK","start_date_local":"2027-02-20T00:00:00",
                      "end_date_local":"2027-03-06T00:00:00","name":"Cold"},
                     {"id":701,"category":"INJURED","start_date_local":"2027-02-22T00:00:00",
                      "end_date_local":"2027-03-06T00:00:00","name":"Calf strain"},
                     {"id":704,"category":"INJURED","start_date_local":"2027-02-24T00:00:00",
                      "end_date_local":"2027-03-05T00:00:00","name":"Achilles"},
                     {"id":703,"category":"INJURED","start_date_local":"2027-02-26T00:00:00",
                      "end_date_local":"2027-03-03T00:00:00","name":"Old knee"}]
                    """.trimIndent(),
            )
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            val state = holder.state.value
            assertEquals(704L, state.plan?.activeSpan?.eventId)
            assertEquals("Injured since Wed 24 Feb. No runs yet this week.", state.weekProgress.sentence(Units.MILES))
            session.close()
        }

    @Test
    fun `a SICK event for today alone, with no end date, leads the week line (§0b AC 39)`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = "{}")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body = """[{"id":705,"category":"SICK","start_date_local":"2027-03-03T00:00:00","name":"Cold"}]""",
            )
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            val state = holder.state.value
            assertEquals("Sick since Wed 3 Mar. No runs yet this week.", state.weekProgress.sentence(Units.MILES))
            session.close()
        }

    @Test
    fun `the chart's ceiling is the shared setting, else the plan's stored peak, else its highest week, none in time (SPEC AC 105)`() =
        runTest {
            var folderDescription: String? = null
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/training-plan",
                body = """{"training_plan_id":7,"training_plan_start_date":"2027-03-01"}""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            server.on(HttpMethod.Get, "/athlete/$OWNER/folders") {
                val description = folderDescription?.let { kotlinx.serialization.json.JsonPrimitive(it) }?.toString() ?: "null"
                respondJson(
                    """[{"id":7,"athlete_id":"$OWNER","name":"Synthetic plan","type":"PLAN","start_date_local":"2027-03-01T00:00:00","description":$description}]""",
                )
            }
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/workouts",
                body = "[${workoutJson(71, 0, 8000)},${workoutJson(72, 2, 10000)},${workoutJson(73, 7, 5000)}]",
            )
            val prefs = PreferencesStore(dir.resolve("preferences.json"))
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)
            val record = PlanRecord(folderId = 7, ownerId = OWNER, athleteId = OWNER, method = MethodId.DANIELS.name, peakCeiling = 30000.0)

            holder.refresh().join()
            // No record: the plan's highest week.
            assertEquals(18000.0, holder.state.value.ceilingM!!, 1e-6)

            prefs.save(AppPreferences(plans = mapOf("7" to record)))
            holder.refresh().join()
            assertEquals(30000.0, holder.state.value.ceilingM!!, 1e-6)

            prefs.save(
                AppPreferences(athletes = mapOf(OWNER to AthleteSettings(volumeCeilingMeters = 40000.0)), plans = mapOf("7" to record)),
            )
            holder.refresh().join()
            assertEquals(30000.0, holder.state.value.ceilingM!!, 1e-6)

            val shared = record.copy(volumeCeilingMeters = 40000.0, volumeCeilingMetersConfigured = true)
            folderDescription = PlanDetailsBlock.descriptionFor(shared, null)
            holder.refresh().join()
            assertEquals(40000.0, holder.state.value.ceilingM!!, 1e-6)

            // A time-based plan's ceiling is in seconds, which the distance chart cannot draw.
            val timePlan = record.copy(method = MethodId.SINGLES.name)
            prefs.save(AppPreferences(plans = mapOf("7" to timePlan)))
            folderDescription = PlanDetailsBlock.descriptionFor(timePlan, null)
            holder.refresh().join()
            assertNull(holder.state.value.ceilingM)
            assertNull(
                holder.state.value
                    .volumeChart(Units.MILES)
                    .ceiling,
            )
            session.close()
        }

    @Test
    fun `shared details stand in for missing history and merge into only matching local records`() =
        runTest {
            val shared = PlanRecord(folderId = 7, ownerId = OWNER, athleteId = OWNER, method = MethodId.DANIELS.name, pacesEstimated = true)
            val description = JsonPrimitive(PlanDetailsBlock.descriptionFor(shared, null))
            var folderAthlete = OWNER
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/training-plan",
                body = """{"training_plan_id":7,"training_plan_start_date":"2027-03-01"}""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            server.on(HttpMethod.Get, "/athlete/$OWNER/folders") {
                respondJson(
                    """[{"id":7,"name":"Synthetic plan","type":"PLAN","athlete_id":"$folderAthlete","start_date_local":"2027-03-01T00:00:00","description":$description}]""",
                )
            }
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = "[${workoutJson(71, 0, 8000)},${workoutJson(72, 2, 10000)}]")
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()
            assertEquals(
                true,
                holder.state.value.plan
                    ?.pacesEstimated,
            )
            assertTrue(holder.state.value.localRecordMissing)

            val preferences = PreferencesStore(dir.resolve("preferences.json"))
            preferences.save(AppPreferences(plans = mapOf("7" to shared.copy(pacesEstimated = false))))
            val folderReads = server.requests.count { it.path == "/athlete/$OWNER/folders" }
            holder.refresh().join()

            assertEquals(
                true,
                holder.state.value.plan
                    ?.pacesEstimated,
            )
            assertFalse(holder.state.value.localRecordMissing)
            assertNotNull(holder.state.value.ceilingM)
            assertEquals(folderReads + 1, server.requests.count { it.path == "/athlete/$OWNER/folders" })

            listOf(
                shared.copy(ownerId = "foreign-owner", pacesEstimated = false),
                shared.copy(athleteId = "foreign-athlete", pacesEstimated = false),
                shared.copy(folderId = 8, pacesEstimated = false),
            ).forEach { foreignRecord ->
                preferences.save(AppPreferences(plans = mapOf("7" to foreignRecord)))
                holder.refresh().join()
                assertTrue(holder.state.value.localRecordMissing)
                assertEquals(
                    true,
                    holder.state.value.plan
                        ?.pacesEstimated,
                )
            }

            folderAthlete = "foreign-athlete"
            preferences.save(AppPreferences(plans = mapOf("7" to shared)))
            holder.refresh().join()
            assertTrue(holder.state.value.localRecordMissing)
            assertEquals(
                false,
                holder.state.value.plan
                    ?.pacesEstimated,
            )
            session.close()
        }

    @Test
    fun `a plan applied with no start date still shows its stored peak as the ceiling`() =
        runTest {
            planWithoutDates("""{"training_plan_id":7}""")
            val record = PlanRecord(folderId = 7, ownerId = OWNER, athleteId = OWNER, method = MethodId.DANIELS.name, peakCeiling = 30000.0)
            PreferencesStore(dir.resolve("preferences.json")).save(AppPreferences(plans = mapOf("7" to record)))
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            assertNotNull(holder.state.value.plan)
            assertEquals(30000.0, holder.state.value.ceilingM!!, 1e-6)
            session.close()
        }

    @Test
    fun `a load stopped by data it can't read leaves loading, says so and logs only the failure's kind`() =
        runTest {
            planWithoutDates("""{"training_plan_id":7,"training_plan_start_date":"not a date"}""")
            val logged = mutableListOf<String>()
            val session =
                AthleteSession(
                    testClient(server),
                    OWNER,
                    listOf(OWNER),
                    AppServices({ server.engine }, InMemorySecretStore(), PreferencesStore(dir.resolve("preferences.json")), clock, {}, {
                        logged += it
                    }),
                )
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            assertFalse(holder.state.value.loading)
            assertEquals(LOAD_FAILED, holder.state.value.error)
            assertEquals(listOf("Load failed: DateTimeFormatException"), logged.filter { it.startsWith("Load failed") })
            session.close()
        }

    @Test
    fun `a desktop load stopped by anything else logs the failure's kind`() =
        runTest {
            val logged = mutableListOf<String>()
            val session =
                AthleteSession(
                    testClient(server),
                    OWNER,
                    listOf(OWNER),
                    AppServices({ server.engine }, InMemorySecretStore(), PreferencesStore(dir.resolve("preferences.json")), clock, {}, {
                        logged += it
                    }),
                )
            var status: String? = null

            LoadRunner(backgroundScope, {
                loadErrorText(it)
            }, session.services.logger) { _, error -> status = error }.launch { error("unreadable") }.join()

            assertEquals(LOAD_FAILED, status)
            assertEquals(listOf("Load failed: IllegalStateException"), logged)
            session.close()
        }

    /** The owner's plan 7, applied as [trainingPlan] says, with two workouts and nothing else on record. */
    private fun planWithoutDates(trainingPlan: String) {
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = trainingPlan)
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
        server.onJson(
            HttpMethod.Get,
            "/athlete/$OWNER/folders",
            body = """[{"id":7,"athlete_id":"$OWNER","name":"Synthetic plan","type":"PLAN"}]""",
        )
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = "[${workoutJson(71, 0, 8000)},${workoutJson(72, 2, 10000)}]")
    }

    @Test
    fun `an unreadable preferences file reads as none, so the dashboard and its plan-based ceiling still load`() =
        runTest {
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/training-plan",
                body = """{"training_plan_id":7,"training_plan_start_date":"2027-03-01"}""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/folders",
                body =
                    """[{"id":7,"athlete_id":"$OWNER","name":"Synthetic plan",""" +
                        """"type":"PLAN","start_date_local":"2027-03-01T00:00:00"}]""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = "[${workoutJson(71, 0, 8000)},${workoutJson(72, 2, 10000)}]")
            Files.writeString(dir.resolve("preferences.json"), "not json")
            val logged = mutableListOf<String>()
            val session =
                AthleteSession(
                    testClient(server),
                    OWNER,
                    listOf(OWNER),
                    AppServices({ server.engine }, InMemorySecretStore(), PreferencesStore(dir.resolve("preferences.json")), clock, {}, {
                        logged += it
                    }),
                )
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            val state = holder.state.value
            assertNull(state.error)
            assertNotNull(state.plan)
            assertNotNull(state.loadedAt)
            // With no stored record or override, the ceiling is the plan's highest week.
            assertEquals(18000.0, state.ceilingM!!, 1e-6)
            assertTrue(logged.any { "preferences" in it }, "$logged")
            session.close()
        }

    @Test
    fun `a plan asked to start mid-week numbers its weeks as the builder does, its first the lead-in week`() =
        runTest {
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/training-plan",
                body = """{"training_plan_id":7,"training_plan_start_date":"2027-03-01","training_plan":{"id":7,"name":"Synthetic"}}""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = "[${workoutJson(71, 3, 8000)},${workoutJson(72, 20, 10000)}]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/folders",
                body = """[{"id":7,"athlete_id":"$OWNER","name":"Synthetic","type":"PLAN"}]""",
            )
            val prefs = PreferencesStore(dir.resolve("preferences.json"))
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()
            assertEquals(
                "week 1 of 3",
                holder.state.value.plan
                    ?.planWeek,
            )

            // Asked to start on Thursday 4 March: this week is the lead-in, and the plan has two full weeks.
            val record =
                PlanRecord(
                    folderId = 7,
                    ownerId = OWNER,
                    athleteId = OWNER,
                    method = MethodId.DANIELS.name,
                    requestedStartDate = "2027-03-04",
                )
            prefs.save(AppPreferences(plans = mapOf("7" to record)))
            holder.refresh().join()
            assertEquals(
                "lead-in week",
                holder.state.value.plan
                    ?.planWeek,
            )
            session.close()
        }

    @Test
    fun `the plan's season counts down to the record's race and splits a paired run by its workout's planned zones`() =
        runTest {
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/training-plan",
                body =
                    """{"training_plan_id":7,"training_plan_start_date":"2027-02-22",""" +
                        """"training_plan":{"id":7,"name":"Synthetic half"}}""",
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities",
                body = """[{"id":"a1","start_date_local":"2027-03-01T07:00:00","type":"Run","distance":10000,"paired_event_id":501}]""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = "[]")
            val tempo =
                """{"id":72,"folder_id":7,"day":7,"name":"Tempo","workout_doc":{"steps":[""" +
                    """{"text":"warm up","distance":2000,"pace":{"start":530,"end":580,"units":"secs/mi"}},""" +
                    """{"text":"T","distance":6000,"pace":{"start":425,"end":435,"units":"secs/mi"}},""" +
                    """{"text":"cool down","distance":2000,"pace":{"start":530,"end":580,"units":"secs/mi"}}]}}"""
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/workouts",
                body = "[${workoutJson(71, 0, 8000)},$tempo,${workoutJson(73, 14, 12000)},${workoutJson(74, 21, 5000)}]",
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body = """[{"id":501,"category":"WORKOUT","start_date_local":"2027-03-01T00:00:00","name":"Tempo","plan_workout_id":72}]""",
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/folders",
                body = """[{"id":7,"athlete_id":"$OWNER","name":"Synthetic half","type":"PLAN"}]""",
            )
            val record =
                PlanRecord(
                    folderId = 7,
                    ownerId = OWNER,
                    athleteId = OWNER,
                    method = MethodId.DANIELS.name,
                    raceDate = "2027-03-21",
                    raceDistanceMeters = HALF_MARATHON_M,
                    goalTimeSec = 6300,
                )
            PreferencesStore(dir.resolve("preferences.json")).save(AppPreferences(plans = mapOf("7" to record)))
            val session = session()
            val holder = DashboardHolder(session, backgroundScope)

            holder.refresh().join()

            val plan = assertNotNull(holder.state.value.plan)
            val season = assertNotNull(plan.season)
            assertEquals("Synthetic half", season.planName)
            assertEquals(SeasonRace(LocalDate.of(2027, 3, 21).toKotlinLocalDate(), HALF_MARATHON_M, 6300), season.race)
            assertEquals(18L, season.daysToGo)
            assertEquals(1, season.current)
            assertEquals(listOf(BASE, BUILD, PEAK, TAPER), season.weeks.map { it.phase })
            assertEquals(listOf(false, false, false, true), season.weeks.map { it.race })
            // The tempo plans 6 of its 10 km at T, so 6 km of the 10 km run are threshold and faster.
            assertEquals(mapOf(LocalDate.of(2027, 3, 1).toKotlinLocalDate() to WeekSplit(4000.0, 6000.0)), plan.weekSplits)
            session.close()
        }

    private fun workoutJson(
        id: Long,
        day: Int,
        metres: Int,
    ) = """{"id":$id,"folder_id":7,"day":$day,"name":"Easy","workout_doc":{"steps":""" +
        """[{"text":"easy","distance":$metres,"pace":{"start":530,"end":580,"units":"secs/mi"}}]}}"""

    private companion object {
        const val OWNER = "i900001"
        const val COACHED = "i900002"
        const val OTHER = "i900003"
        const val FAILING = "i900004"
    }
}
