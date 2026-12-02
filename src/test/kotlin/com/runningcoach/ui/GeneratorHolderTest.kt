package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.CreateResult
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.VerificationRunner
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.LOOKBACK_WEEKS
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.DayOfWeek
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GeneratorHolderTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val today = PlanFixtures.TODAY
    private val clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
    private val store by lazy { PreferencesStore(dir.resolve("preferences.json")) }

    /** A holder whose coroutines, generation and preference I/O all run on the test scheduler. */
    private fun TestScope.holder(compute: CoroutineDispatcher? = null): Pair<AthleteSession, GeneratorHolder> {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val services = AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, testDispatcher)
        val session = AthleteSession(testClient(server), OWNER, listOf(OWNER, COACHED), services)
        val writer = PlanWriter(session, VerificationRunner(session))
        val holder = GeneratorHolder(session, writer, backgroundScope, compute ?: testDispatcher)
        // Starts the athlete-change and write-lock collectors before the test acts.
        testScheduler.runCurrent()
        return session to holder
    }

    /**
     * The owner's lookback: the week of Feb 22 has the most distance (10 + 8 km + a 5 km race = 23 km, 6900 s) and the
     * week of Feb 15 the most time (15 km in 7200 s); the current week's run never counts. The 20 km weeks of Feb 1
     * and Feb 8 give a 4-week current volume a 5-run Daniels plan can start from.
     */
    private fun ownerActivities(appliedPlanId: Long? = null) {
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/training-plan", body = """{"training_plan_id":$appliedPlanId,"timezone":"UTC"}""")
        server.onJson(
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
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/activities/.+", body = """[{"id":"a4","icu_intervals":[]}]""")
    }

    private fun coachedActivities() {
        server.onJson(HttpMethod.Get, "/athlete/$COACHED/training-plan", body = """{"timezone":"UTC"}""")
        server.onJson(
            HttpMethod.Get,
            "/athlete/$COACHED/activities",
            body = """[{"id":"b1","start_date_local":"2027-02-23T07:00:00","type":"Run","distance":12000,"moving_time":4000}]""",
        )
    }

    /** Fills a valid 12-week 10K request on top of the loaded anchors and ceiling. */
    private fun GeneratorHolder.fillValidForm() {
        val start = PlanRequestValidator.defaultStartDate(today)
        setName("Spring 10K")
        setRaceDate(start.plusWeeks(11).with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY)).toString())
        setRaceDistance(TEN_K_M)
    }

    @Test
    fun `AC 81 loading the generator and previewing a plan sends no POST, PUT or DELETE`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()

            holder.load().join()
            holder.fillValidForm()
            holder.setCeiling("${PlanFixtures.GENEROUS_CEILING}").join()
            holder.preview().join()

            val state = holder.state.value
            assertNull(state.error)
            assertEquals(AnchorSource.RACE, state.selectedAnchor?.source)
            assertNotNull(state.preview, "${state.validation} ${state.fieldErrors}")
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `AC 82 with no stored ceiling the default is the best completed week in distance for Daniels and time for Singles`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()

            holder.load().join()
            assertEquals("23000", holder.state.value.ceilingInput)

            holder.setMethod(MethodId.SINGLES)
            assertEquals("7200", holder.state.value.ceilingInput)
            session.close()
        }

    @Test
    fun `AC 82 a ceiling set for athlete A is stored for A only and athlete B still shows its default`() =
        runTest {
            ownerActivities()
            coachedActivities()
            val (session, holder) = holder()
            holder.load().join()

            holder.setCeiling("30000").join()

            val athletes = store.load().athletes
            assertEquals(30000.0, athletes[OWNER]?.volumeCeilingMeters)
            assertNull(athletes[COACHED])
            session.select(COACHED)
            testScheduler.runCurrent()
            assertEquals("12000", holder.state.first { it.ceilingInput.isNotEmpty() }.ceilingInput)
            session.select(OWNER)
            testScheduler.runCurrent()
            assertEquals("30000", holder.state.first { it.ceilingInput.isNotEmpty() }.ceilingInput)
            session.close()
        }

    @Test
    fun `a ceiling typed in miles is stored in metres and shown as typed until the stored value changes elsewhere`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()
            assertEquals("14.3", holder.state.value.ceilingText(Units.MILES.metres))

            holder.setCeilingIn("20.0", Units.MILES.metres).join()

            assertEquals("32186.88", holder.state.value.ceilingInput)
            assertEquals(32186.88, store.load().athletes[OWNER]?.volumeCeilingMeters)
            assertEquals("20.0", holder.state.value.ceilingText(Units.MILES.metres))
            // Another unit shows the stored value converted, not the miles text.
            assertEquals("32.2", holder.state.value.ceilingText(Units.KILOMETRES.metres))

            holder.setMethod(MethodId.SINGLES)
            assertEquals("120", holder.state.value.ceilingText(60.0))
            session.close()
        }

    @Test
    fun `AC 90 declining the replace prompt sends no POST, PUT or DELETE`() =
        runTest {
            ownerActivities(appliedPlanId = APPLIED_ID)
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/folders", body = "[]")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
            val (session, holder) = holder()
            holder.load().join()
            holder.fillValidForm()
            holder.setCeiling("${PlanFixtures.GENEROUS_CEILING}").join()
            holder.preview().join()

            holder.createAndApply().join()
            assertEquals(
                APPLIED_ID,
                holder.state.value.replacePrompt
                    ?.currentPlanId,
            )
            val requestsAtPrompt = server.requests.size
            holder.declineReplace()

            assertNull(holder.state.value.replacePrompt)
            assertNull(holder.state.value.result)
            assertEquals(requestsAtPrompt, server.requests.size)
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    /** The owner's library: an initially empty folder list that grows with the POSTs, and an apply PUT that is echoed. */
    private fun ownerWrites() {
        val folders = mutableListOf<String>()
        var nextWorkoutId = WORKOUT_ID_BASE
        server.on(HttpMethod.Get, "/athlete/$OWNER/folders") { respondJson(folders.joinToString(",", "[", "]")) }
        server.on(HttpMethod.Post, "/athlete/$OWNER/folders") {
            folders += """{"id":$FOLDER_ID,"name":"Spring 10K"}"""
            respondJson("""{"id":$FOLDER_ID,"name":"Spring 10K"}""")
        }
        server.on(HttpMethod.Post, "/athlete/$OWNER/workouts") { respondJson("""{"id":${nextWorkoutId++}}""") }
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", body = "[]")
        server.on(HttpMethod.Put, "/athlete/$OWNER/training-plan") { respondJson(server.requests.last().body) }
        server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
    }

    /** Loads the owner, fills a valid form and previews it. */
    private suspend fun GeneratorHolder.previewValidPlan() {
        load().join()
        fillValidForm()
        setCeiling("${PlanFixtures.GENEROUS_CEILING}").join()
        preview().join()
        assertNotNull(state.value.preview, "${state.value.validation} ${state.value.fieldErrors}")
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
            assertEquals("POST" to "/athlete/$OWNER/folders", server.writes().first().let { it.method to it.path })
            assertTrue(server.writes().none { it.method == "PUT" })
            session.close()
        }

    @Test
    fun `AC 91 confirming the replace prompt applies the new plan and sends no DELETE`() =
        runTest {
            ownerActivities(appliedPlanId = APPLIED_ID)
            ownerWrites()
            val (session, holder) = holder()
            holder.previewValidPlan()
            holder.createAndApply().join()
            assertNotNull(holder.state.value.replacePrompt)
            assertTrue(server.writes().isEmpty())

            holder.confirmReplace().join()

            val state = holder.state.value
            assertNull(state.replacePrompt)
            assertTrue(assertIs<CreateResult.Success>(state.result).applied)
            assertEquals("PUT" to "/athlete/$OWNER/training-plan", server.writes().last().let { it.method to it.path })
            assertTrue(server.requests.none { it.method == "DELETE" })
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
    fun `AC 82 the lookback fetch starts on the Monday of the oldest week the default ceiling counts`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()

            holder.load().join()

            val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            val oldest = server.requests.first { it.path == "/athlete/$OWNER/activities" }.query["oldest"]
            assertEquals(monday.minus(LOOKBACK_WEEKS.toLong(), ChronoUnit.WEEKS).toString(), oldest)
            session.close()
        }

    @Test
    fun `AC 81 a preview computed for inputs edited meanwhile is dropped`() =
        runTest {
            ownerActivities()
            val gate = GatedDispatcher()
            val (session, holder) = holder(compute = gate)
            holder.load().join()
            holder.fillValidForm()
            holder.setCeiling("${PlanFixtures.GENEROUS_CEILING}").join()

            val preview = holder.preview()
            testScheduler.runCurrent()
            holder.setName("Autumn 10K")
            gate.release()
            preview.join()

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
    fun `AC 89 a replace prompt raised for an athlete switched away from is dropped`() =
        runTest {
            ownerActivities(appliedPlanId = APPLIED_ID)
            coachedActivities()
            lateinit var current: AthleteSession
            server.on(HttpMethod.Get, "/athlete/$OWNER/folders") {
                current.select(COACHED)
                respondJson("[]")
            }
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/events", body = "[]")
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

            assertTrue(server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `AC 88 a write started before an athlete switch applies to the athlete it was started for and its result waits for them`() =
        runTest {
            ownerActivities()
            ownerWrites()
            coachedActivities()
            val (session, holder) = holder()
            holder.previewValidPlan()

            val write = holder.createAndApply()
            session.select(COACHED)
            write.join()
            testScheduler.runCurrent()

            assertEquals(listOf("/athlete/$OWNER/training-plan"), server.writes().filter { it.method == "PUT" }.map { it.path })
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

            val daniels = holder.setCeiling("30000")
            holder.setMethod(MethodId.SINGLES)
            val singles = holder.setCeiling("9000")
            daniels.join()
            singles.join()

            val stored = store.load().athletes.getValue(OWNER)
            assertEquals(30000.0, stored.volumeCeilingMeters)
            assertEquals(9000.0, stored.volumeCeilingSeconds)
            session.close()
        }

    @Test
    fun `AC 92 a verification read failing after the writes is reported as an error`() =
        runTest {
            ownerActivities()
            val folders = mutableListOf<String>()
            server.on(HttpMethod.Get, "/athlete/$OWNER/folders") { respondJson(folders.joinToString(",", "[", "]")) }
            server.on(HttpMethod.Post, "/athlete/$OWNER/folders") {
                folders += """{"id":$FOLDER_ID,"name":"Spring 10K"}"""
                respondJson("""{"id":$FOLDER_ID,"name":"Spring 10K"}""")
            }
            server.onJson(HttpMethod.Post, "/athlete/$OWNER/workouts", body = """{"id":$WORKOUT_ID_BASE}""")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", HttpStatusCode.BadRequest, "{}")
            val (session, holder) = holder()
            holder.previewValidPlan()

            holder.createOnly().join()

            val state = holder.state.value
            assertTrue(state.error.orEmpty().startsWith("Creating the plan stopped:"), state.error)
            assertNull(state.result)
            session.close()
        }

    /** Holds the write's pre-write folder check until the returned gate completes. */
    private fun gateFolderCheck(): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        server.on(HttpMethod.Get, "/athlete/$OWNER/folders") {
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
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/folders", body = """[{"id":$FOLDER_ID,"name":"Spring 10K"}]""")
            server.onJson(HttpMethod.Post, "/athlete/$OWNER/folders", body = """{"id":$FOLDER_ID,"name":"Spring 10K"}""")
            server.onJson(HttpMethod.Post, "/athlete/$OWNER/workouts", body = """{"id":$WORKOUT_ID_BASE}""")
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/workouts", HttpStatusCode.BadRequest, "{}")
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
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `AC 82 a ceiling typed just before switching methods back and forth is kept`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()

            val save = holder.setCeiling("30000")
            holder.setMethod(MethodId.SINGLES)
            holder.setMethod(MethodId.DANIELS)

            assertEquals("30000", holder.state.value.ceilingInput)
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
            assertTrue(server.writes().isEmpty())
            session.close()
        }

    @Test
    fun `AC 82 clearing the ceiling supersedes the pending save and survives a method switch`() =
        runTest {
            ownerActivities()
            val (session, holder) = holder()
            holder.load().join()

            val typed = holder.setCeiling("30000")
            val cleared = holder.setCeiling("")
            holder.setMethod(MethodId.SINGLES)
            holder.setMethod(MethodId.DANIELS)
            typed.join()
            cleared.join()

            assertEquals("", holder.state.value.ceilingInput)
            assertNull(store.load().athletes[OWNER]?.volumeCeilingMeters)
            session.close()
        }

    private companion object {
        const val OWNER = "i900001"
        const val COACHED = "i900002"
        const val APPLIED_ID = 55L
        const val FOLDER_ID = 4200L
        const val WORKOUT_ID_BASE = 9000L
    }
}
