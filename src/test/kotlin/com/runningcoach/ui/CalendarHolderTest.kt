package com.runningcoach.ui

import com.runningcoach.app.AppEvent
import com.runningcoach.app.AppEvents
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.ActivityInterval
import com.runningcoach.domain.Availability
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.SpanKind
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinYearMonth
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
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CalendarHolderTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val clock = Clock.fixed(Instant.parse("2027-03-03T12:00:00Z"), ZoneOffset.UTC)

    private fun session(vararg coached: String) =
        AthleteSession(
            testClient(server),
            OWNER,
            listOf(OWNER, *coached),
            AppServices({ server.engine }, InMemorySecretStore(), PreferencesStore(dir.resolve("preferences.json")), clock, {}, {}),
        )

    private fun ownerFolders() {
        server.onJson(
            HttpMethod.Get,
            "/athlete/$OWNER/folders",
            body =
                """
                [{"id":7,"name":"Wednesday plan","athlete_id":"$OWNER","start_date_local":"2027-03-03T00:00:00"},
                 {"id":8,"name":"Monday plan","athlete_id":"$OWNER","start_date_local":"2027-03-01T00:00:00"},
                 {"id":9,"name":"Other Monday plan","athlete_id":"$OWNER","start_date_local":"2027-03-01T00:00:00"}]
                """.trimIndent(),
        )
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = """[{"id":81,"folder_id":8,"day":0,"name":"Easy"}]""")
    }

    @Test
    fun `AC 80 the calendar exposes the applied plan id and a Wednesday-start folder is misaligned`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":7}""")
            ownerFolders()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)

            holder.refresh().join()

            val applied = holder.state.value
            assertNull(applied.error)
            assertEquals(7L, applied.appliedPlanId)
            assertEquals(7L, applied.selectedFolderId)
            val misaligned = assertIs<FolderCalendar.Misaligned>(applied.calendar)
            assertTrue("WEDNESDAY" in misaligned.error, misaligned.error)

            holder.selectFolder(8).join()

            val monday = holder.state.value
            assertEquals(7L, monday.appliedPlanId)
            assertEquals(8L, monday.selectedFolderId)
            val aligned = assertIs<FolderCalendar.Aligned>(monday.calendar)
            assertEquals(listOf(LocalDate.of(2027, 3, 1)), aligned.dated.map { it.second.toJavaLocalDate() })
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `kept prior-plan workouts on the desktop calendar show their source and stay uneditable`() =
        runTest {
            val requestedStart = LocalDate.of(2027, 3, 10)
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/training-plan",
                body = """{"training_plan_id":9,"training_plan_start_date":"2027-03-08","timezone":"UTC"}""",
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/folders",
                body =
                    """[{"id":8,"name":"Base plan","athlete_id":"$OWNER","start_date_local":"2027-03-01T00:00:00"},{"id":9,"name":"New plan","athlete_id":"$OWNER","start_date_local":"2027-03-08T00:00:00"}]""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = """[{"id":91,"folder_id":9,"day":2,"name":"New easy"}]""")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body =
                    """
                    [
                      {"id":601,"category":"WORKOUT","start_date_local":"2027-03-04T00:00:00","name":"Old easy","plan_folder_id":8,"plan_workout_id":81,"type":"Run"},
                      {"id":602,"category":"WORKOUT","start_date_local":"2027-03-10T00:00:00","name":"New easy","plan_folder_id":9,"plan_workout_id":91,"type":"Run"}
                    ]
                    """.trimIndent(),
            )
            PreferencesStore(dir.resolve("preferences.json")).save(
                AppPreferences(
                    plans =
                        mapOf(
                            "9" to
                                PlanRecord(
                                    9,
                                    OWNER,
                                    OWNER,
                                    MethodId.DANIELS.name,
                                    requestedStartDate = requestedStart.toString(),
                                ),
                        ),
                ),
            )
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)

            holder.refresh().join()

            val kept =
                holder.state.value
                    .entries()
                    .single { it.event?.id == 601L }
            assertEquals("From Base plan · Old easy", kept.title)
            assertNull(kept.workout)
            assertFalse(kept.notApplied)
            session.close()
        }

    @Test
    fun `switching athlete reloads the calendar on the new athlete's applied plan`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":7}""")
            server.onJson(HttpMethod.Get, "/athlete/$COACHED/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            listOf(OWNER, COACHED).forEach { id ->
                server.onJson(HttpMethod.Get, "/athlete/$id/activities", body = "[]")
                server.onJson(HttpMethod.Get, "/athlete/$id/events", body = "[]")
            }
            val session = session(COACHED)
            val holder = testCalendarHolder(session, backgroundScope)
            holder.refresh().join()
            holder.selectFolder(9).join()
            val ownerRequests = server.requests.size

            session.select(COACHED)
            val reloaded = holder.state.first { it.appliedPlanId == 8L && !it.loading }

            assertNull(reloaded.error)
            assertEquals(8L, reloaded.selectedFolderId)
            val athletePaths =
                server.requests
                    .drop(ownerRequests)
                    .map { it.path }
                    .filterNot { it.startsWith("/athlete/$OWNER/") }
            assertEquals(
                setOf("/athlete/$COACHED", "/athlete/$COACHED/training-plan", "/athlete/$COACHED/activities", "/athlete/$COACHED/events"),
                athletePaths.toSet(),
            )
            session.close()
        }

    @Test
    fun `a failed reload after an athlete switch shows none of the previous athlete's calendar`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            server.onJson(HttpMethod.Get, "/athlete/$COACHED/training-plan", HttpStatusCode.Forbidden, "{}")
            ownerFolders()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body = """[{"id":501,"category":"WORKOUT","start_date_local":"2027-03-01T00:00:00"}]""",
            )
            val session = session(COACHED)
            val holder = testCalendarHolder(session, backgroundScope)
            holder.refresh().join()
            assertEquals(
                1,
                holder.state.value
                    .entries()
                    .size,
            )
            holder.select(
                holder.state.value
                    .entries()
                    .single(),
            )

            session.select(COACHED)
            val failed = holder.state.first { it.error != null }

            assertNull(failed.appliedPlanId)
            assertNull(failed.selectedFolderId)
            assertNull(failed.calendar)
            assertTrue(failed.weeks.isEmpty())
            assertNull(failed.selected)
            assertEquals(3, failed.folders.size)
            session.close()
        }

    @Test
    fun `an activity run after the last planned date still completes its paired workout`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body = """[{"id":501,"category":"WORKOUT","start_date_local":"2027-03-01T00:00:00"}]""",
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities",
                body = """[{"id":"a1","start_date_local":"2027-03-02T07:00:00","type":"Run","paired_event_id":501}]""",
            )
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)

            holder.refresh().join()

            // The grid reads runs from a week before its first Monday through today.
            val query = server.requests.last { it.path == "/athlete/$OWNER/activities" }.query
            assertEquals("2027-02-22", query["oldest"])
            assertEquals("2027-03-03", query["newest"])
            assertEquals(
                listOf(EntryState.COMPLETED),
                holder.state.value
                    .entries()
                    .map { it.state },
            )
            session.close()
        }

    @Test
    fun `the grid reads the recorded intervals of runs paired with a workout, so a done one can say it ran off target`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body = """[{"id":501,"category":"WORKOUT","start_date_local":"2027-03-01T00:00:00"}]""",
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities",
                body =
                    """[{"id":"a1","start_date_local":"2027-03-01T07:00:00","type":"Run","paired_event_id":501},""" +
                        """{"id":"a2","start_date_local":"2027-03-02T07:00:00","type":"Run"}]""",
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities/.+",
                body = """[{"id":"a1","icu_intervals":[{"type":"WORK","elapsed_time":900,"distance":3500.0}]}]""",
            )
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)

            holder.refresh().join()

            // Only the paired run's intervals are read.
            assertEquals(
                listOf("/athlete/$OWNER/activities/a1"),
                server.requests
                    .map {
                        it.path
                    }.filter { it.startsWith("/athlete/$OWNER/activities/") },
            )
            val done =
                holder.state.value
                    .entries()
                    .single { it.state == EntryState.COMPLETED }
            assertEquals(listOf(ActivityInterval("WORK", 900, 3500.0)), done.activity?.intervals)
            session.close()
        }

    @Test
    fun `a failed read of the recorded intervals still shows the month, its done workout without them`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body = """[{"id":501,"category":"WORKOUT","start_date_local":"2027-03-01T00:00:00"}]""",
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities",
                body = """[{"id":"a1","start_date_local":"2027-03-01T07:00:00","type":"Run","paired_event_id":501}]""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities/.+", HttpStatusCode.BadRequest, "{}")
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)

            holder.refresh().join()

            assertTrue(server.requests.any { it.path == "/athlete/$OWNER/activities/a1" })
            val state = holder.state.value
            assertNull(state.error)
            val done = state.entries().single { it.state == EntryState.COMPLETED }
            assertEquals(emptyList(), done.activity?.intervals)
            assertNull(done.paceMissSecPerMi)
            session.close()
        }

    @Test
    fun `the month grid reads the events and runs over its weeks and steps between months`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body = """[{"id":501,"category":"WORKOUT","start_date_local":"2027-03-01T00:00:00","name":"Easy","plan_workout_id":81}]""",
            )
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)

            holder.refresh().join()

            val march = holder.state.value
            assertEquals(YearMonth.of(2027, 3).toKotlinYearMonth(), march.month)
            assertEquals(5, march.weeks.size)
            val chip =
                march.weeks
                    .first()
                    .days
                    .first()
                    .entries
                    .single()
            assertEquals(EntryState.MISSED, chip.state)
            assertEquals(81L, chip.workout?.id)
            // The grid runs 2027-03-01..2027-04-04; events and runs are read a week past each edge.
            assertTrue(
                server.requests.any {
                    it.path == "/athlete/$OWNER/events" &&
                        it.query["oldest"] == "2027-02-22" &&
                        it.query["newest"] == "2027-04-11"
                },
            )

            holder.stepMonth(1).join()

            val april = holder.state.value
            assertEquals(YearMonth.of(2027, 4).toKotlinYearMonth(), april.month)
            assertEquals(LocalDate.of(2027, 3, 29).toKotlinLocalDate(), april.weeks.first().monday)
            assertEquals(5, april.weeks.size)
            // The March 1 workout is outside April's rows, though the fake server returns it for every range.
            assertTrue(april.entries().isEmpty())
            assertTrue(
                server.requests.any {
                    it.path == "/athlete/$OWNER/events" &&
                        it.query["oldest"] == "2027-03-22" &&
                        it.query["newest"] == "2027-05-09"
                },
            )
            // A month whose read starts after today has no runs to read.
            assertTrue(server.requests.none { it.path == "/athlete/$OWNER/activities" && it.query["oldest"] == "2027-03-22" })
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `read cost - a month step reads only that month's events and runs, never the athlete, plan or folders again`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)
            holder.refresh().join()
            val loaded = server.requests.size

            holder.stepMonth(-1).join()
            holder.stepMonth(1).join()

            val stepped = server.requests.drop(loaded).map { it.path }
            assertTrue(stepped.isNotEmpty())
            assertEquals(setOf("/athlete/$OWNER/events", "/athlete/$OWNER/activities"), stepped.toSet(), "$stepped")
            session.close()
        }

    @Test
    fun `the grid reads events from a year before it and drops one that ended before it (AC 148)`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body = """[{"id":501,"category":"WORKOUT","start_date_local":"2026-12-01T00:00:00"}]""",
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities",
                body = """[{"id":"a1","start_date_local":"2027-03-02T07:00:00","type":"Run","paired_event_id":501}]""",
            )
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)

            holder.refresh().join()

            assertTrue(
                server.requests.any {
                    it.path == "/athlete/$OWNER/events" && it.query["oldest"] == "2026-03-01" && it.query["newest"] == "2027-02-21"
                },
            )
            // The December workout is not kept, so the run it was paired with shows unplanned.
            assertEquals(
                listOf(EntryState.UNPLANNED),
                holder.state.value
                    .entries()
                    .map { it.state },
            )
            session.close()
        }

    @Test
    fun `an event read from before the grid whose end_date_local still covers it is kept (AC 148)`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body =
                    """[{"id":502,"category":"WORKOUT","start_date_local":"2026-12-01T00:00:00",""" +
                        """"end_date_local":"2027-03-05T00:00:00"}]""",
            )
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/activities",
                body =
                    """[{"id":"a2","start_date_local":"2027-03-02T07:00:00","type":"Run","paired_event_id":502},""" +
                        """{"id":"a3","start_date_local":"2027-03-03T07:00:00","type":"Run"}]""",
            )
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)

            holder.refresh().join()

            assertNull(holder.state.value.error)
            assertEquals(5, holder.state.value.weeks.size)
            // Kept, so the paired run gets no UNPLANNED chip; only the unpaired control run does.
            assertEquals(
                listOf(LocalDate.of(2027, 3, 3).toKotlinLocalDate()),
                holder.state.value
                    .entries()
                    .filter { it.state == EntryState.UNPLANNED }
                    .map { it.date },
            )
            session.close()
        }

    @Test
    fun `month navigation before the first refresh finishes still builds the grid`() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            server.on(HttpMethod.Get, "/athlete/$OWNER/training-plan") {
                entered.complete(Unit)
                release.await()
                respondJson("""{"training_plan_id":8}""")
            }
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body = """[{"id":502,"category":"WORKOUT","start_date_local":"2027-04-06T00:00:00","name":"Easy","plan_workout_id":81}]""",
            )
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)

            // The first refresh is still waiting for the applied plan.
            entered.await()
            holder.stepMonth(1).join()

            val april = holder.state.value
            assertEquals(YearMonth.of(2027, 4).toKotlinYearMonth(), april.month)
            assertEquals(LocalDate.of(2027, 3, 29).toKotlinLocalDate(), april.weeks.first().monday)
            assertEquals(listOf(EntryState.PLANNED), april.entries().map { it.state })

            release.complete(Unit)
            val refreshed = holder.state.first { it.appliedPlanId == 8L && !it.loading }
            assertEquals(YearMonth.of(2027, 4).toKotlinYearMonth(), refreshed.month)
            assertEquals(
                81L,
                refreshed
                    .entries()
                    .single()
                    .workout
                    ?.id,
            )
            assertNull(refreshed.error)
            session.close()
        }

    @Test
    fun `a failed load can be retried with refresh`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", HttpStatusCode.Forbidden, "{}")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)
            holder.state.first { it.error != null }

            holder.refresh().join()

            assertNull(holder.state.value.error)
            assertEquals(8L, holder.state.value.appliedPlanId)
            assertEquals(5, holder.state.value.weeks.size)
            session.close()
        }

    @Test
    fun `a finished write reloads the folders and the applied plan`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":7}""")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":10}""")
            ownerFolders()
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/folders",
                body =
                    """[{"id":7,"name":"Wednesday plan","athlete_id":"$OWNER"},""" +
                        """{"id":10,"name":"New plan","athlete_id":"$OWNER","start_date_local":"2027-03-08T00:00:00"}]""",
            )
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)
            val busy = MutableStateFlow(true)
            holder.withLock(LockState(listOf(LockSource(busy, { it }))))
            val events = followCalendar(holder)
            holder.state.first { it.appliedPlanId == 7L && !it.loading }

            session.writes.runOrBusy(OWNER, "busy") { "wrote" }
            events.emit(AppEvent.PlanApplied(OWNER, 10))

            val reloaded = holder.state.first { it.appliedPlanId == 10L && !it.loading }
            assertTrue(reloaded.folders.any { it.id == 10L })
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    private fun followCalendar(holder: CalendarHolder): AppEvents =
        AppEvents().also { events ->
            events.followShared({ _, _ -> }, {}, {}, reloadCalendar = { holder.reloadAfterChange() }) {}
        }

    /**
     * A calendar whose applied plan is [applied]'s, folders 7 to 10 in the library (10 a new Monday plan), and whose
     * event reads fail while [eventsFail] says so.
     */
    private fun switchingPlans(
        applied: () -> Long,
        eventsFail: () -> Boolean = { false },
    ) {
        server.on(HttpMethod.Get, "/athlete/$OWNER/training-plan") { respondJson("""{"training_plan_id":${applied()}}""") }
        server.onJson(
            HttpMethod.Get,
            "/athlete/$OWNER/folders",
            body =
                """
                [{"id":7,"name":"Wednesday plan","athlete_id":"$OWNER","start_date_local":"2027-03-03T00:00:00"},
                 {"id":8,"name":"Monday plan","athlete_id":"$OWNER","start_date_local":"2027-03-01T00:00:00"},
                 {"id":10,"name":"New plan","athlete_id":"$OWNER","start_date_local":"2027-03-01T00:00:00"}]
                """.trimIndent(),
        )
        server.onJson(
            HttpMethod.Get,
            "/athlete/$OWNER/workouts",
            body = """[{"id":81,"folder_id":8,"day":0,"name":"Easy"},{"id":101,"folder_id":10,"day":1,"name":"Long"}]""",
        )
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
        server.on(HttpMethod.Get, "/athlete/$OWNER/events") {
            if (eventsFail()) respondJson("{}", HttpStatusCode.InternalServerError) else respondJson("[]")
        }
    }

    @Test
    fun `a write that applies another plan moves the calendar from the applied plan to it`() =
        runTest {
            var applied = 7L
            switchingPlans({ applied })
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)
            val events = followCalendar(holder)
            val before = holder.state.first { it.appliedPlanId == 7L && !it.loading && it.weeks.isNotEmpty() }
            assertEquals(7L, before.selectedFolderId)

            applied = 10L
            session.writes.runOrBusy(OWNER, "busy") { "wrote" }
            events.emit(AppEvent.PlanApplied(OWNER, 10))

            val after = holder.state.first { it.appliedPlanId == 10L && !it.loading }
            assertEquals(10L, after.selectedFolderId, "the plan the write applied")
            val aligned = assertIs<FolderCalendar.Aligned>(after.calendar)
            assertEquals(listOf(101L), aligned.dated.map { it.first.id }, "its workouts")
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `a write that applies another plan keeps a plan the user picked that was not applied`() =
        runTest {
            var applied = 7L
            switchingPlans({ applied })
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)
            val events = followCalendar(holder)
            holder.state.first { it.appliedPlanId == 7L && !it.loading }
            holder.selectFolder(8).join()

            applied = 10L
            session.writes.runOrBusy(OWNER, "busy") { "wrote" }
            events.emit(AppEvent.PlanApplied(OWNER, 10))

            val after = holder.state.first { it.appliedPlanId == 10L && !it.loading }
            assertEquals(8L, after.selectedFolderId, "their pick")
            assertEquals(listOf(81L), assertIs<FolderCalendar.Aligned>(after.calendar).dated.map { it.first.id })
            session.close()
        }

    @Test
    fun `RR-2 a month read failing after the plan changed clears the grid and its detail and shows the error`() =
        runTest {
            var applied = 8L
            var eventsFail = false
            switchingPlans({ applied }, { eventsFail })
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)
            val events = followCalendar(holder)
            holder.state.first { it.appliedPlanId == 8L && !it.loading && it.weeks.isNotEmpty() }
            // The new plan, not applied yet, shows its workout as a chip, whose detail is open.
            holder.selectFolder(10).join()
            val chip =
                holder.state.value.weeks
                    .flatMap { it.days }
                    .flatMap { it.entries }
                    .single()
            holder.select(chip)
            assertNotNull(holder.state.value.selected)

            applied = 10L
            eventsFail = true
            session.writes.runOrBusy(OWNER, "busy") { "wrote" }
            events.emit(AppEvent.PlanApplied(OWNER, 10))

            val failed = holder.state.first { it.appliedPlanId == 10L && !it.loading && it.error != null }
            assertEquals(10L, failed.selectedFolderId)
            assertEquals(emptyList(), failed.weeks, "no grid built for the previous plan")
            assertNull(failed.selection)
            assertNull(failed.shownSelection(docked = true))

            // Read again once the events read, the grid is the new plan's.
            eventsFail = false
            holder.refresh().join()
            val reread = holder.state.value
            assertNull(reread.error)
            assertTrue(reread.weeks.isNotEmpty())
            session.close()
        }

    @Test
    fun `RR-2 a month read failing after another month is chosen clears the grid and shows the error`() =
        runTest {
            var eventsFail = false
            switchingPlans({ 8L }, { eventsFail })
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)
            holder.state.first { !it.loading && it.weeks.isNotEmpty() }

            eventsFail = true
            holder.stepMonth(1).join()

            val failed = holder.state.value
            assertEquals(YearMonth.of(2027, 4).toKotlinYearMonth(), failed.month)
            assertNotNull(failed.error)
            assertEquals(emptyList(), failed.weeks, "no March grid under April")
            session.close()
        }

    @Test
    fun `the open workout follows the rebuilt grid and closes on an athlete switch`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            server.onJson(HttpMethod.Get, "/athlete/$COACHED/training-plan", body = """{"training_plan_id":7}""")
            ownerFolders()
            listOf(OWNER, COACHED).forEach { id ->
                server.onJson(HttpMethod.Get, "/athlete/$id/activities", body = "[]")
                server.onJson(
                    HttpMethod.Get,
                    "/athlete/$id/events",
                    body = """[{"id":501,"category":"WORKOUT","start_date_local":"2027-03-01T00:00:00","plan_workout_id":81}]""",
                )
            }
            val session = session(COACHED)
            val holder = testCalendarHolder(session, backgroundScope)
            holder.refresh().join()
            holder.select(
                holder.state.value
                    .entries()
                    .single(),
            )

            holder.refresh().join()

            val reopened = assertNotNull(holder.state.value.selected)
            assertTrue(reopened in holder.state.value.entries())

            session.select(COACHED)
            holder.state.first { it.appliedPlanId == 7L && !it.loading && it.weeks.isNotEmpty() }
            assertNull(holder.state.value.selected)
            session.close()
        }

    @Test
    fun `selecting a span opens its first and last covered day and its note (§0b AC 30)`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body =
                    """
                    [{"id":601,"category":"INJURED","start_date_local":"2027-02-24T00:00:00",
                      "end_date_local":"2027-03-04T00:00:00","name":"Calf strain","description":"Physio on Friday"},
                     {"id":602,"category":"WORKOUT","start_date_local":"2027-03-02T00:00:00","plan_workout_id":81}]
                    """.trimIndent(),
            )
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)
            holder.refresh().join()
            val spans = holder.state.value.spans()
            // The grid shows the span's visible days, 1 to 3 March, and dims the workout on one of them.
            assertEquals(3, spans.size)
            val workout =
                holder.state.value
                    .entries()
                    .single()
            assertTrue(workout.deEmphasised)

            holder.select(workout)
            holder.select(CalendarSelection.Span(spans.first()))
            holder.refresh().join()

            val state = holder.state.value
            // Opening the span closed the workout's detail; the refresh re-pointed the span's.
            assertNull(state.selected)
            val open = assertIs<CalendarSelection.Span>(state.selection).entry
            assertEquals(LocalDate.of(2027, 2, 24), open.span.first.toJavaLocalDate())
            assertEquals(LocalDate.of(2027, 3, 3), open.span.last.toJavaLocalDate())
            assertEquals("Physio on Friday", open.note)
            assertEquals("Wed 24 Feb – Wed 3 Mar", open.dates)

            holder.clearSelection()
            assertNull(holder.state.value.selection)
            session.close()
        }

    @Test
    fun `a completed run's drawer links to its page on intervals-icu (SPEC AC 110)`() {
        assertEquals("https://intervals.icu/activities/i123", CalendarHolder.activityUrl("i123"))
    }

    @Test
    fun `Close hides the docked drawer, its default included, until a chip is chosen or the month or plan changes (CA-12)`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body =
                    """
                    [{"id":501,"category":"WORKOUT","start_date_local":"2027-03-04T00:00:00","plan_workout_id":81},
                     {"id":502,"category":"WORKOUT","start_date_local":"2027-03-06T00:00:00","plan_workout_id":81}]
                    """.trimIndent(),
            )
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)
            holder.refresh().join()

            fun shownId() = (holder.state.value.shownSelection(docked = true) as? CalendarSelection.Entry)?.entry?.event?.id
            assertEquals(501L, shownId())

            // Closing the default closes the drawer.
            holder.clearSelection()
            assertNull(shownId())
            holder.refresh().join()
            assertNull(shownId())

            // Closing a chosen workout does not bring the default back.
            holder.select(
                holder.state.value
                    .entries()
                    .first { it.event?.id == 502L },
            )
            assertEquals(502L, shownId())
            holder.clearSelection()
            assertNull(shownId())

            // A month change shows the default again, as does a plan change.
            holder.stepMonth(1).join()
            holder.stepMonth(-1).join()
            assertEquals(501L, shownId())
            holder.clearSelection()
            holder.selectFolder(9).join()
            assertEquals(501L, shownId())
            // Overlaid, nothing shows until a chip is chosen.
            assertNull(holder.state.value.shownSelection(docked = false))
            session.close()
        }

    @Test
    fun `an unreadable preferences file leaves the plan picker without methods but still shows the calendar`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(
                HttpMethod.Get,
                "/athlete/$OWNER/events",
                body = """[{"id":501,"category":"WORKOUT","start_date_local":"2027-03-04T00:00:00","plan_workout_id":81}]""",
            )
            Files.writeString(dir.resolve("preferences.json"), "not json")
            val logged = mutableListOf<String>()
            val services =
                AppServices({ server.engine }, InMemorySecretStore(), PreferencesStore(dir.resolve("preferences.json")), clock, {}, {
                    logged += it
                })
            val session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services)
            val holder = testCalendarHolder(session, backgroundScope)

            holder.refresh().join()

            val state = holder.state.value
            assertNull(state.error)
            assertEquals(3, state.folders.size)
            assertEquals(emptyMap(), state.methods)
            assertEquals(YearMonth.of(2027, 3).toKotlinYearMonth(), state.month)
            assertEquals(listOf(501L), state.entries().map { it.event?.id })
            assertTrue(logged.any { "preferences" in it }, "$logged")
            session.close()
        }

    @Test
    fun `the plan picker knows each folder's recorded method from the preferences (CA-6)`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            val record = PlanRecord(folderId = 8, ownerId = OWNER, athleteId = OWNER, method = MethodId.SINGLES.name)
            PreferencesStore(dir.resolve("preferences.json")).save(AppPreferences(plans = mapOf("8" to record)))
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)

            holder.refresh().join()

            assertEquals(mapOf(8L to MethodId.SINGLES), holder.state.value.methods)
            session.close()
        }

    @Test
    fun `only the selected athlete's prefs away periods reach the grid, and an athlete switch swaps them (AC 21)`() =
        runTest {
            listOf(OWNER to 8, COACHED to 9).forEach { (id, plan) ->
                server.onJson(HttpMethod.Get, "/athlete/$id/training-plan", body = """{"training_plan_id":$plan}""")
                server.onJson(HttpMethod.Get, "/athlete/$id/activities", body = "[]")
                server.onJson(HttpMethod.Get, "/athlete/$id/events", body = "[]")
            }
            ownerFolders()
            val conference = AwayPeriodRecord("2027-03-08", "2027-03-10", "LIMITED", maxMinutes = 30, note = "Conference")
            val camp = AwayPeriodRecord("2027-03-15", "2027-03-16", note = "Camp")
            PreferencesStore(dir.resolve("preferences.json")).save(
                AppPreferences(
                    athletes =
                        mapOf(
                            OWNER to AthleteSettings(awayPeriods = listOf(conference)),
                            COACHED to AthleteSettings(awayPeriods = listOf(camp)),
                        ),
                ),
            )
            val session = session(COACHED)
            val holder = testCalendarHolder(session, backgroundScope)

            holder.refresh().join()

            val spans = holder.state.value.spans()
            assertEquals((8..10).map { LocalDate.of(2027, 3, it).toKotlinLocalDate() }, spans.map { it.date })
            val span = spans.map { it.span }.distinct().single()
            assertEquals(SpanKind.AWAY, span.kind)
            assertEquals(Availability.LIMITED, span.effectiveAvailability)
            assertEquals(1800, span.capSec)
            assertEquals("Conference", span.note)
            assertEquals(LocalDate.of(2027, 3, 8) to LocalDate.of(2027, 3, 10), span.first.toJavaLocalDate() to span.last.toJavaLocalDate())
            assertTrue(spans.all { it.hatched })

            session.select(COACHED)
            val coached = holder.state.first { s -> s.appliedPlanId == 9L && !s.loading && s.spans().isNotEmpty() }
            assertEquals(setOf("Camp"), coached.spans().map { it.span.note }.toSet())
            assertEquals((15..16).map { LocalDate.of(2027, 3, it).toKotlinLocalDate() }, coached.spans().map { it.date })

            session.select(OWNER)
            val owner = holder.state.first { s -> s.appliedPlanId == 8L && !s.loading && s.spans().isNotEmpty() }
            assertEquals(setOf("Conference"), owner.spans().map { it.span.note }.toSet())
            session.close()
        }

    @Test
    fun `an open away period's detail follows it after an earlier period is deleted, and closes once it is deleted itself`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            val store = PreferencesStore(dir.resolve("preferences.json"))
            val periods =
                listOf("A" to 8, "B" to 15, "C" to 22).map { (note, day) ->
                    AwayPeriodRecord("2027-03-%02d".format(day), "2027-03-%02d".format(day), note = note)
                }
            store.save(AppPreferences(athletes = mapOf(OWNER to AthleteSettings(awayPeriods = periods))))
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)
            holder.refresh().join()
            holder.select(
                CalendarSelection.Span(
                    holder.state.value
                        .spans()
                        .single { it.span.note == "B" },
                ),
            )

            store.updateAthlete(OWNER) { it.copy(awayPeriods = it.awayPeriods.drop(1)) }
            holder.reloadAwayPeriods().join()

            val followed = assertIs<CalendarSelection.Span>(holder.state.value.selection)
            assertEquals("B", followed.entry.span.note)
            assertEquals(
                listOf("B", "C"),
                holder.state.value
                    .spans()
                    .map { it.span.note },
            )

            store.updateAthlete(OWNER) { it.copy(awayPeriods = it.awayPeriods.filter { p -> p.note != "B" }) }
            holder.reloadAwayPeriods().join()

            assertNull(holder.state.value.selection)
            session.close()
        }

    @Test
    fun `away periods are read once per refresh, kept across month steps and reloaded alone after a change, without intervals-icu`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            val store = PreferencesStore(dir.resolve("preferences.json"))

            fun storeAway(note: String) =
                store.save(
                    AppPreferences(
                        athletes =
                            mapOf(
                                OWNER to AthleteSettings(awayPeriods = listOf(AwayPeriodRecord("2027-03-08", "2027-03-08", note = note))),
                            ),
                    ),
                )
            storeAway("First")
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)
            holder.refresh().join()

            // A month step reads the month's events and runs, not the preferences.
            storeAway("Second")
            holder.stepMonth(1).join()
            holder.stepMonth(-1).join()
            assertEquals(
                listOf("First"),
                holder.state.value
                    .spans()
                    .map { it.span.note },
            )

            val requests = server.requests.size
            holder.reloadAwayPeriods().join()

            assertEquals(
                listOf("Second"),
                holder.state.value
                    .spans()
                    .map { it.span.note },
            )
            assertEquals(requests, server.requests.size)
            session.close()
        }

    @Test
    fun `unreadable preferences show the grid with a note that away periods are missing, until they read again`() =
        runTest {
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":8}""")
            ownerFolders()
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            val file = dir.resolve("preferences.json")
            Files.writeString(file, "not json")
            val session = session()
            val holder = testCalendarHolder(session, backgroundScope)

            holder.refresh().join()

            assertTrue(holder.state.value.awayUnreadable)
            assertNull(holder.state.value.error)
            assertTrue(
                holder.state.value.weeks
                    .isNotEmpty(),
            )

            PreferencesStore(file).save(AppPreferences())
            holder.reloadAwayPeriods().join()

            assertFalse(holder.state.value.awayUnreadable)
            session.close()
        }

    /** Every chip on the grid. */
    private fun CalendarState.entries() = weeks.flatMap { w -> w.days.flatMap { it.entries } }

    /** Every span piece on the grid. */
    private fun CalendarState.spans() = weeks.flatMap { w -> w.days.flatMap { it.spans } }

    private companion object {
        const val OWNER = "i900001"
        const val COACHED = "i900002"
    }
}
