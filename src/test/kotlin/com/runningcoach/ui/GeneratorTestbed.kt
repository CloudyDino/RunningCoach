package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.VerificationRunner
import com.runningcoach.app.testPlanDetailsWriter
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.defaultStartDate
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.toJavaDayOfWeek
import kotlinx.datetime.toKotlinLocalDate
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters

/**
 * The plan builder's holder on a [FakeIntervalsServer] and a preferences file of its own in [dir], with synthetic
 * athletes, for every holder-level test of the plan builder. A scenario that needs another server or preferences file
 * builds another testbed in a directory of its own.
 */
internal class GeneratorTestbed(
    dir: Path,
    today: LocalDate = PlanFixtures.TODAY,
) {
    val server = FakeIntervalsServer()
    val today: LocalDate = today
    val store = PreferencesStore(Files.createDirectories(dir).resolve("preferences.json"))
    private val clock = Clock.fixed(today.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)

    /** The default start, the Monday after [today]. */
    val start: LocalDate = PlanRequestValidator.defaultStartDate(today)

    /** A 12-week plan's race day: the Saturday of the default start's 12th week. */
    val raceDate: LocalDate = start.plusWeeks(RACE_WEEKS - 1L).with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY.toJavaDayOfWeek()))

    /**
     * A holder whose coroutines and preference I/O run on [scope]'s scheduler, and generation there too unless on
     * [compute]; its own coroutines in [holderScope], by default [scope]'s background scope; [onWritten] runs after each
     * write that may have created anything, and [onApplied] after each that may have changed the applied plan.
     */
    fun holder(
        scope: TestScope,
        compute: CoroutineDispatcher? = null,
        holderScope: CoroutineScope = scope.backgroundScope,
        onWritten: () -> Unit = {},
        onApplied: (athleteId: String, folderId: Long?) -> Unit = { _, _ -> },
        onPlanGenerated: () -> Unit = {},
    ): Pair<AthleteSession, SharedGeneratorHolder> {
        val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val services = AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, dispatcher)
        val session = AthleteSession(testClient(server), OWNER, listOf(OWNER, COACHED), services)
        val holder =
            SharedGeneratorHolder(
                AppGeneratorSession(session, { loadErrorText(it, session) }, services.logger),
                PlanWriter(session, VerificationRunner(session)),
                holderScope,
                compute ?: dispatcher,
                onWritten,
                onApplied,
                planDetailsWriter = testPlanDetailsWriter(session),
                log = services.logger,
                onPlanGenerated = onPlanGenerated,
            )
        // Starts the athlete-change and write-lock collectors before the test acts.
        scope.testScheduler.runCurrent()
        return session to holder
    }

    /**
     * A plan builder as a device that must first check each athlete's plan history builds it: loading only once
     * [historyReadyFor] names the selected athlete; its coroutines run on [scope]'s scheduler.
     */
    fun gatedHolder(
        scope: TestScope,
        historyReadyFor: Flow<String?>,
    ): Pair<AthleteSession, SharedGeneratorHolder> {
        val dispatcher = StandardTestDispatcher(scope.testScheduler)
        return gatedHolder(scope.backgroundScope, dispatcher, historyReadyFor).also { scope.testScheduler.runCurrent() }
    }

    /** [gatedHolder] whose coroutines run in [scope] and on [dispatcher], for a screen test with real dispatchers. */
    fun gatedHolder(
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        historyReadyFor: Flow<String?>,
    ): Pair<AthleteSession, SharedGeneratorHolder> {
        val services = AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, dispatcher)
        val session = AthleteSession(testClient(server), OWNER, listOf(OWNER, COACHED), services)
        val holder =
            SharedGeneratorHolder(
                AppGeneratorSession(session, { it.message.orEmpty() }, {}),
                PlanWriter(session, VerificationRunner(session)),
                scope,
                dispatcher,
                historyReadyFor = historyReadyFor,
            )
        return session to holder
    }

    /**
     * Serves [athleteId]'s reads: [weeks] completed weeks before today's of [weeklyRuns] runs a week of [runMiles], Monday
     * on, the week's last run [longRunMiles] when given; with [race], a 25:00 5K race this Monday named [RACE_NAME], the
     * anchor; [events] (null: the read fails); its [profile] (null: the read fails); and [appliedPlanId] applied.
     */
    fun athlete(
        athleteId: String,
        weeklyRuns: Int = 4,
        runMiles: Double = 5.0,
        weeks: Int = 8,
        activityRecords: List<Pair<LocalDate, String>>? = null,
        longRunMiles: Double? = null,
        events: String? = "[]",
        profile: String? = null,
        appliedPlanId: Long? = null,
        race: Boolean = true,
        skipEvents: Boolean = false,
    ) {
        val monday = mondayOnOrBefore(today)

        fun run(
            id: String,
            day: LocalDate,
            miles: Double,
        ) = day to
            """{"id":"$id","start_date_local":"${day}T07:00:00","type":"Run","distance":${miles * METERS_PER_MILE},""" +
            """"moving_time":${(miles * EASY_SEC_PER_MILE).toInt()}}"""
        val runs =
            (1..weeks).flatMap { week ->
                (0 until weeklyRuns).map { i ->
                    val miles = if (i == weeklyRuns - 1) longRunMiles ?: runMiles else runMiles
                    run("r$week-$i", monday.minusWeeks(week.toLong()).plusDays(i.toLong()), miles)
                }
            }
        val races =
            listOf(
                monday to
                    """{"id":"race","name":"$RACE_NAME","start_date_local":"${monday}T09:00:00","type":"Run","distance":5000,""" +
                    """"moving_time":1500,"elapsed_time":1500,"race":true}""",
            ).filter { race }
        server.onJson(
            HttpMethod.Get,
            "/athlete/$athleteId/training-plan",
            body = """{"training_plan_id":$appliedPlanId,"timezone":"UTC"}""",
        )
        server.on(HttpMethod.Get, "/athlete/$athleteId/activities") { request ->
            val range = LocalDate.parse(request.url.parameters["oldest"])..LocalDate.parse(request.url.parameters["newest"])
            respondJson((activityRecords ?: (runs + races)).filter { it.first in range }.joinToString(",", "[", "]") { it.second })
        }
        server.onJson(HttpMethod.Get, "/athlete/$athleteId/activities/.+", body = """[{"id":"race","icu_intervals":[]}]""")
        if (!skipEvents) {
            if (events == null) {
                server.onJson(HttpMethod.Get, "/athlete/$athleteId/events", status = HttpStatusCode.BadRequest, body = "{}")
            } else {
                server.onJson(HttpMethod.Get, "/athlete/$athleteId/events", body = events)
            }
        }
        if (profile != null) server.onJson(HttpMethod.Get, "/athlete/$athleteId", body = profile)
    }

    /** A calendar read held open: [reading] completes once a load has sent it, and it is answered once [release] completes. */
    class HeldRead {
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }

    /**
     * Holds [athleteId]'s next events read until released, then answers [body]. Register it before [athlete], whose
     * events then answer every later read.
     */
    fun holdEvents(
        athleteId: String,
        body: String,
    ): HeldRead {
        val held = HeldRead()
        server.on(HttpMethod.Get, "/athlete/$athleteId/events") {
            held.reading.complete(Unit)
            held.release.await()
            respondJson(body)
        }
        return held
    }

    /** Names the plan and sets a 12-week 10K race on [raceDate], at a ceiling every such plan fits under. */
    fun fillRace(
        holder: SharedGeneratorHolder,
        distanceM: Double = TEN_K_M,
    ) {
        holder.setName("Spring race")
        holder.setRaceDate(raceDate.toKotlinLocalDate())
        holder.setRaceDistance(distanceM)
        holder.setCeilingIn("${PlanFixtures.GENEROUS_CEILING}", 1.0)
    }

    companion object {
        const val OWNER = "i900061"
        const val COACHED = "i900062"
        const val EASY_SEC_PER_MILE = 540.0
        const val RACE_NAME = "Parkrun"
        private const val RACE_WEEKS = 12

        // Three runs and a long run a week, in miles, meeting every distance's performance tier but the Singles
        // marathon's, so the goal prefills (user feedback 2026-12-05).
        const val TIER_RUN_MILES = 8.0
        const val TIER_LONG_RUN_MILES = 12.0

        /**
         * A calendar event's JSON: [category] from [first] through [last], its exclusive end the day after, with its
         * [availability] and cap in seconds when given and any [extra] fields.
         */
        fun event(
            id: Long,
            category: String,
            first: LocalDate,
            last: LocalDate = first,
            name: String = category.lowercase(),
            availability: String? = null,
            capSec: Int? = null,
            extra: String = "",
        ): String =
            """{"id":$id,"category":"$category","start_date_local":"${first}T00:00:00","end_date_local":"${last.plusDays(1)}T00:00:00",""" +
                """"name":"$name"""" +
                (availability?.let { ""","training_availability":"$it"""" } ?: "") +
                (capSec?.let { ""","max_training_time":$it""" } ?: "") +
                extra + "}"
    }
}

/**
 * Runs a load whose calendar read [held] holds, making [edit] while that read is in flight, after the load has read the
 * preferences and activities and before it writes the form; returns the state once the load has finished.
 */
internal suspend fun SharedGeneratorHolder.loadAround(
    held: GeneratorTestbed.HeldRead,
    edit: () -> Unit,
): GeneratorState {
    val load = load()
    held.reading.await()
    edit()
    held.release.complete(Unit)
    load.join()
    return state.value
}

/** The state once the load the last step started has finished: it starts on the test scheduler, then waits for the server. */
internal suspend fun SharedGeneratorHolder.reloaded(): GeneratorState {
    state.first { it.loading }
    return state.first { !it.loading }
}

/**
 * Waits out the plan builder's [SharedGeneratorHolder.AUTO_PREVIEW_DELAY_MS] on the test's virtual clock, and a moment past it,
 * so the preview the last input change scheduled has been built, as it is after that pause in the app.
 */
internal suspend fun waitForPreview() = delay(SharedGeneratorHolder.AUTO_PREVIEW_DELAY_MS + 1)
