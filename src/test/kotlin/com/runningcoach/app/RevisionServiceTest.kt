package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.ActivityDto
import com.runningcoach.data.AthleteDto
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.DeletedWorkoutRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.data.EventDto
import com.runningcoach.data.FolderDto
import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.IntervalsJson
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.data.MovedEventRecord
import com.runningcoach.data.PaceTargetDto
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.StepDto
import com.runningcoach.data.StretchRecord
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.data.WeekLevelsRecord
import com.runningcoach.data.WorkoutCreateDto
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.data.WorkoutDto
import com.runningcoach.data.WorkoutUpdateDto
import com.runningcoach.domain.CheckNames
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.FitnessProjection
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.FolderWorkout
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanGoalInput
import com.runningcoach.domain.PlanRevision
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.RealignOption
import com.runningcoach.domain.RealignProposal
import com.runningcoach.domain.RealignedPlan
import com.runningcoach.domain.Realigner
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.Revisable
import com.runningcoach.domain.RevisionNames
import com.runningcoach.domain.RevisionOp
import com.runningcoach.domain.Rule
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.StepAmount
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.WellnessRecord
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.formatShortDate
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.statedAmount
import com.runningcoach.domain.weekIndexFrom
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.bodyText
import com.runningcoach.testing.respondJson
import com.runningcoach.testing.testClient
import com.runningcoach.ui.DesktopAcceptPolicy
import com.runningcoach.ui.DesktopSuggestionsSession
import com.runningcoach.ui.RealignHolder
import com.runningcoach.ui.RealignState
import com.runningcoach.ui.SuggestionsHolder
import com.runningcoach.ui.awayCardNotes
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path
import java.time.Clock
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Away Accept end to end on [FakeIntervalsServer] (SPEC AC 69–73, 215, 219–221, 225): an applied 10-week Daniels 10K plan,
 * peaking in its ninth week before race week, its whole taper, built here with a down week (its fourth), by an athlete who ran every
 * workout so far. By default it is analysed on
 * Wednesday of that down week with a 14-day away period in its weeks 6 and 7; a test may move [today] and the period.
 */
class RevisionServiceTest {
    @TempDir
    lateinit var dir: Path

    private val server = FakeIntervalsServer()
    private val method = DanielsMethod()
    private val racePlan: GeneratedPlan =
        PlanFixtures.generate(
            PlanFixtures.athleteRequest(
                method,
                weeks = 10,
                ceilingFactor = RISING_CEILING,
                downWeekEvery = 3,
            ),
        )

    // The applied plan, by default the Race plan; [useBasePlan] makes it a Base plan from the same Monday.
    private var plan: GeneratedPlan = racePlan
    private val start = plan.spec.folderStart.toJavaLocalDate()
    private var today: LocalDate = start.plusWeeks(3).plusDays(2)
    private val tomorrow: LocalDate get() = today.plusDays(1)
    private val revisedStart: LocalDate get() = mondayOnOrBefore(tomorrow)
    private var awayFirst: LocalDate = start.plusWeeks(5)
    private var awayLast: LocalDate = awayFirst.plusDays(13)

    // Days of the plan the athlete did not run; none by default.
    private var missed: DateStretch? = null

    // Further days of the plan the athlete rested; none by default.
    private var rested: Set<LocalDate> = emptySet()

    // The app clock reads [today] as it is when read, so a test may move the day on (past midnight) mid-test.
    private val clock: Clock =
        object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId): Clock = this

            override fun instant(): Instant = today.atStartOfDay(ZoneOffset.UTC).toInstant()
        }
    private val store by lazy { PreferencesStore(dir.resolve("preferences.json")) }

    private var replacedRecord: PlanRecord = recordOf(plan)

    /** The generated plan's workouts as intervals.icu holds them in the replaced folder, with the docs it parsed. */
    private var oldWorkouts: List<WorkoutDto> = workoutsOf(plan)

    private fun recordOf(plan: GeneratedPlan): PlanRecord = DtoMapping.planRecord(plan, OLD_ID, OWNER, OWNER).copy(goalTimeSec = GOAL_50_00)

    private fun workoutsOf(plan: GeneratedPlan): List<WorkoutDto> =
        plan.workouts.mapIndexed { i, w ->
            WorkoutDto(OLD_WORKOUT_BASE + i, OLD_ID, w.day, w.name, w.description, "Run", WorkoutDocDto(steps = w.steps.map(::stepDto)))
        }

    /**
     * Makes the applied plan a [weeks]-week Daniels plan to a [raceDistanceM] race of the same athlete from the Race plan's
     * Monday, by the same request values. Call it before [Library].
     */
    private fun useRacePlan(
        weeks: Int,
        raceDistanceM: Double,
    ) {
        val request =
            PlanFixtures.athleteRequest(
                method,
                weeks = weeks,
                ceilingFactor = RISING_CEILING,
                downWeekEvery = 3,
            )
        val goal = assertIs<PlanGoalInput.Race>(request.goal).copy(distanceM = raceDistanceM)
        plan = PlanFixtures.generate(request.copy(goal = goal))
        check(plan.spec.folderStart.toJavaLocalDate() == start)
        replacedRecord = recordOf(plan)
        oldWorkouts = workoutsOf(plan)
    }

    /**
     * Makes the applied plan a 12-week Daniels Base plan of the same athlete from the Race plan's Monday, by the same
     * request values, so Realign offers Shift later after a layoff (SPEC AC 141). Call it before [Library].
     */
    private fun useBasePlan() {
        val race = racePlan.spec
        plan =
            PlanFixtures.generate(
                PlanFixtures
                    .request(
                        method,
                        planType = PlanType.BASE,
                        baseWeeks = BASE_WEEKS,
                        currentVolume = race.currentVolume,
                        ceiling = race.volumeCeiling,
                        recentLongestRun = race.basis.recentLongestRun,
                        downWeekEvery = 3,
                    ).copy(startDate = race.startDate),
            )
        check(plan.spec.folderStart.toJavaLocalDate() == start)
        replacedRecord = recordOf(plan)
        oldWorkouts = workoutsOf(plan)
    }

    /** A stateful stand-in for the owner's library, applied plan, calendar and history. */
    private inner class Library(
        wellnessBody: String = "[]",
        startingCtl: Int? = 53,
        startingAtl: Int? = 61,
    ) {
        val folders =
            mutableListOf(
                FolderDto(
                    OLD_ID,
                    NAME,
                    "PLAN",
                    "${start}T00:00:00",
                    OWNER,
                    startingCtl = startingCtl,
                    startingAtl = startingAtl,
                ),
            )
        val workouts = oldWorkouts.toMutableList()
        var applied: Long? = OLD_ID
        var appliedStart: LocalDate = start
        val deletedEvents = mutableListOf<Long>()
        var onTrainingPlanRead: () -> Unit = {}
        var onWorkoutPost: () -> Unit = {}

        // Fails the calendar read of what a replace deletes, years ahead, which no analysis reads.
        var failReplaceRead = false
        private var nextFolderId = REVISED_ID
        private var nextWorkoutId = REVISED_WORKOUT_BASE

        init {
            server.on(HttpMethod.Get, "/athlete/$OWNER/folders") { respondJson(json(folders.toList())) }
            server.on(HttpMethod.Post, "/athlete/$OWNER/folders") { request ->
                val body = Json.parseToJsonElement(request.bodyText()).jsonObject
                val folder =
                    FolderDto(
                        nextFolderId++,
                        body.getValue("name").jsonPrimitive.content,
                        "PLAN",
                        body.getValue("start_date_local").jsonPrimitive.content,
                        OWNER,
                        description = body["description"]?.jsonPrimitive?.content,
                        startingCtl = body["starting_ctl"]?.jsonPrimitive?.content?.toInt(),
                        startingAtl = body["starting_atl"]?.jsonPrimitive?.content?.toInt(),
                    )
                folders += folder
                respondJson(json(folder))
            }
            server.on(HttpMethod.Get, "/athlete/$OWNER/workouts") { respondJson(json(workouts.toList())) }
            server.on(HttpMethod.Post, "/athlete/$OWNER/workouts") { request ->
                onWorkoutPost()
                val body = IntervalsJson.decodeFromString(WorkoutCreateDto.serializer(), request.bodyText())
                val workout =
                    WorkoutDto(nextWorkoutId++, body.folderId, body.day, body.name, body.description, "Run", parsed(body.description))
                workouts += workout
                respondJson(json(workout))
            }
            server.on(HttpMethod.Get, "/athlete/$OWNER/training-plan") {
                onTrainingPlanRead()
                heldTrainingPlan?.let { hold ->
                    heldTrainingPlan = null
                    hold.reached.complete(Unit)
                    hold.release.await()
                }
                val plan = applied?.let { id -> FolderDto(id, folders.single { it.id == id }.name) }
                respondJson(
                    json(
                        TrainingPlanDto(
                            trainingPlanId = applied,
                            trainingPlanStartDate = "$appliedStart".takeIf { plan != null },
                            timezone = "UTC",
                            trainingPlan = plan,
                        ),
                    ),
                )
            }
            server.on(HttpMethod.Put, "/athlete/$OWNER/workouts/\\d+") { request ->
                val id =
                    request.url.encodedPath
                        .substringAfterLast('/')
                        .toLong()
                val body = IntervalsJson.decodeFromString(WorkoutUpdateDto.serializer(), request.bodyText())
                val i = workouts.indexOfFirst { it.id == id }
                val old = workouts[i]
                val doc = runCatching { parsed(checkNotNull(body.description)) }.getOrDefault(old.workoutDoc)
                workouts[i] = old.copy(name = body.name, description = body.description, workoutDoc = doc)
                respondJson(json(workouts[i]))
            }
            server.on(HttpMethod.Put, "/athlete/$OWNER/training-plan") { request ->
                val text = request.bodyText()
                val body = Json.parseToJsonElement(text).jsonObject
                applied =
                    body
                        .getValue("training_plan_id")
                        .jsonPrimitive.content
                        .toLong()
                appliedStart = LocalDate.parse(body.getValue("training_plan_start_date").jsonPrimitive.content)
                respondJson(text)
            }
            server.on(HttpMethod.Get, "/athlete/$OWNER/events") { request ->
                val newest = LocalDate.parse(request.url.parameters["newest"])
                if (failReplaceRead && newest > today.plusYears(1)) {
                    respondJson("{}", HttpStatusCode.ServiceUnavailable)
                } else {
                    respondJson(json(events()))
                }
            }
            // An event follows its workout's text, as [events] derives it, so a PUT of the same text need only answer with it.
            server.on(HttpMethod.Put, "/athlete/$OWNER/events/\\d+") { request ->
                val id =
                    request.url.encodedPath
                        .substringAfterLast('/')
                        .toLong()
                respondJson(json(events().single { it.id == id }))
            }
            server.on(HttpMethod.Delete, "/athlete/$OWNER/events/\\d+") { request ->
                deletedEvents +=
                    request.url.encodedPath
                        .substringAfterLast('/')
                        .toLong()
                respondJson("{}")
            }
            server.on(HttpMethod.Get, "/athlete/$OWNER/activities") { request ->
                val range = LocalDate.parse(request.url.parameters["oldest"])..LocalDate.parse(request.url.parameters["newest"])
                respondJson(json(history().filter { LocalDate.parse(it.startDateLocal.take(DATE_LENGTH)) in range }))
            }
            server.onJson(HttpMethod.Get, "/athlete/$OWNER/wellness", body = wellnessBody)
            server.onJson(HttpMethod.Get, "/athlete/$OWNER", body = json(AthleteDto(OWNER)))
        }

        /**
         * The calendar: every workout of the replaced folder, which applying another plan leaves in place (Manual check
         * M2), and, once one is applied, the applied folder's workouts from its start, each holding its workout's text; none
         * that was deleted.
         */
        private fun events(): List<EventDto> {
            val folderStarts = folders.associate { it.id to LocalDate.parse(checkNotNull(it.startDateLocal).take(DATE_LENGTH)) }
            return workouts
                .filter { it.folderId == OLD_ID || it.folderId == applied }
                .map { w ->
                    val date = folderStarts.getValue(checkNotNull(w.folderId)).plusDays(checkNotNull(w.day).toLong())
                    EventDto(EVENT_BASE + w.id, "WORKOUT", "${date}T00:00:00", w.name, w.folderId, w.id, description = w.description)
                }.filter { it.id !in deletedEvents }
        }
    }

    private inline fun <reified T> json(value: T): String = IntervalsJson.encodeToString(value)

    /** The docs intervals.icu parses from workout texts a realigned plan generated anew, by text ([known]). */
    private val knownDocs = mutableMapOf<String, WorkoutDocDto>()

    /**
     * The doc intervals.icu parses from a posted [description]: a replaced folder's workout text as it was, a realigned
     * plan's text as generated ([knownDocs]), or a single easy step `- <label> <miles>mi <fast>/mi-<slow>/mi Pace
     * intensity=active`, the only text a revision writes anew.
     */
    private fun parsed(description: String): WorkoutDocDto {
        oldWorkouts.firstOrNull { it.description == description }?.let { return checkNotNull(it.workoutDoc) }
        knownDocs[description]?.let { return it }
        val step = description.lines().single { it.startsWith("- ") }
        val match = checkNotNull(SINGLE_STEP.matchEntire(step)) { step }
        val (label, miles, fast, slow) = match.destructured
        val pace = PaceTargetDto(seconds(fast), seconds(slow), "secs/mi")
        return WorkoutDocDto(
            steps = listOf(StepDto(text = label, distance = miles.toDouble() * METERS_PER_MILE, intensity = "active", pace = pace)),
        )
    }

    private fun seconds(pace: String): Double = pace.split(":").let { (m, s) -> m.toDouble() * SECONDS_PER_MINUTE + s.toDouble() }

    private fun stepDto(node: StepNode): StepDto =
        when (node) {
            is RepeatBlock -> StepDto(reps = node.reps, steps = node.steps.map(::stepDto))
            is LeafStep -> {
                val amount = node.statedAmount
                StepDto(
                    text = node.label,
                    distance = (amount as? StepAmount.Distance)?.meters,
                    duration = (amount as? StepAmount.Time)?.seconds?.toDouble(),
                    intensity = node.intensity.wire,
                    pace = node.pace?.let { PaceTargetDto(it.fastSecPerMi, it.slowSecPerMi, "secs/mi") },
                )
            }
        }

    /**
     * Every workout of the plan through today run as planned, but on the [missed] days, at 9:00/mi, after six weeks
     * before it each running the plan's first week again.
     */
    private fun history(): List<ActivityDto> {
        val firstWeek = plan.workouts.filter { it.weekIndex == 0 }
        val before = (1..HISTORY_WEEKS).flatMap { w -> firstWeek.map { it.date.toJavaLocalDate().minusWeeks(w.toLong()) to it.volume } }
        val planned =
            plan.workouts
                .filter {
                    it.date <= today.toKotlinLocalDate() &&
                        missed?.let { m -> it.date in m.first..m.last } != true &&
                        it.date.toJavaLocalDate() !in rested
                }.map {
                    it.date.toJavaLocalDate() to
                        it.volume
                }
        return (before + planned).mapIndexed { i, (date, metres) ->
            val seconds = (metres / METERS_PER_MILE * EASY_PACE_SEC).toInt()
            ActivityDto("a$i", "${date}T07:00:00", "Run", metres, seconds, seconds)
        }
    }

    private lateinit var session: AthleteSession

    /** A request held: [reached] once it arrives, answered once [release] completes. */
    private class Hold {
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }

    /** When set, the next training-plan read is held by it, and it is cleared. */
    private var heldTrainingPlan: Hold? = null

    private fun TestScope.services(): AppServices =
        AppServices({ server.engine }, InMemorySecretStore(), store, clock, {}, {}, StandardTestDispatcher(testScheduler))

    private fun TestScope.revisions(): RevisionService {
        session = AthleteSession(testClient(server), OWNER, listOf(OWNER), services())
        return RevisionService(session, PlanWriter(session, VerificationRunner(session)))
    }

    /** Stores the replaced plan's record, as [record], and the athlete's away [periods], by default the one away period. */
    private fun storePrefs(
        record: PlanRecord = replacedRecord,
        periods: List<AwayPeriodRecord> = listOf(AwayPeriodRecord("$awayFirst", "$awayLast")),
    ) = store.update {
        it.copy(plans = mapOf("$OLD_ID" to record)).withAthlete(OWNER) { s -> s.copy(awayPeriods = periods) }
    }

    private fun storeSharedRecord(
        library: Library,
        record: PlanRecord,
    ) {
        store.update { it.copy(plans = it.plans + (record.folderId.toString() to record)) }
        val index = library.folders.indexOfFirst { it.id == record.folderId }
        if (index >= 0) {
            val folder = library.folders[index]
            library.folders[index] = folder.copy(description = PlanDetailsBlock.descriptionFor(record, folder.description))
        }
    }

    private suspend fun analyse(): AnalysisContext = AnalysisService(session).analyse(null, null)

    private fun AnalysisContext.away(): Suggestion = suggestions.single { it.ruleId == RuleIds.AWAY }

    private val Suggestion.revise: SuggestionAction.ReviseForAway get() = action as SuggestionAction.ReviseForAway

    /** The DELETE of each calendar event of the replaced folder's workouts dated after today, in date order. */
    private fun replacedDeletes(): List<String> {
        val ahead = oldWorkouts.filter { oldDate(it.id) > today }.sortedBy { oldDate(it.id) }
        return ahead.map { "DELETE /athlete/$OWNER/events/${EVENT_BASE + it.id}" }
    }

    /** The first day a plan changes today: today, or tomorrow when the history holds a run today (REQUEST 14). */
    private fun firstDay(): LocalDate = if (history().any { it.startDateLocal.startsWith("$today") }) tomorrow else today

    /** The date of the replaced folder's workout [id]. */
    private fun oldDate(id: Long): LocalDate = start.plusDays(checkNotNull(oldWorkouts.single { it.id == id }.day).toLong())

    /**
     * A confirmed replace of the plan [planId], counting no workouts, for the refusals that come before any prompt is
     * raised: such a confirmation must not get a write past them.
     */
    private fun confirmedFor(planId: Long) = ReplaceToken(planId, emptySet())

    /** Analyses, then accepts the Away card: the replace prompt, then the confirmed write. */
    private suspend fun accepted(revisions: RevisionService): Triple<AnalysisContext, CreateResult.NeedsReplaceConfirmation, CreateResult> {
        val context = analyse()
        val ctx = checkNotNull(context.accept)
        val prompt =
            assertIs<CreateResult.NeedsReplaceConfirmation>(
                revisions.acceptAway(context.away(), ctx, OWNER),
            )
        val result =
            revisions.acceptAway(
                context.away(),
                ctx,
                OWNER,
                prompt.token,
            )
        return Triple(context, prompt, result)
    }

    @Test
    fun `AC 69, 71, 225 the revised folder holds the workouts after today with the card's ops, dates kept, and replaces the old ones`() =
        runTest {
            val library = Library()
            storePrefs()
            val revisions = revisions()
            val context = analyse()
            val card = context.away()
            assertTrue(card.writable, "$card")

            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(revisions.acceptAway(card, checkNotNull(context.accept), OWNER))

            assertEquals(OLD_ID, prompt.token.planId)
            assertTrue(server.writes().isEmpty(), "nothing before the prompt is confirmed: ${server.writes()}")

            val result =
                revisions.acceptAway(
                    card,
                    checkNotNull(context.accept),
                    OWNER,
                    prompt.token,
                )

            val success = assertIs<CreateResult.Success>(result)
            assertTrue(success.report.passed, "${success.report}")
            val writes = server.writes()
            assertEquals(
                listOf("POST /athlete/$OWNER/folders") + List(success.workoutIds.size) { "POST /athlete/$OWNER/workouts" } +
                    "PUT /athlete/$OWNER/training-plan" + replacedDeletes(),
                writes.map { "${it.method} ${it.path}" },
                "no PUT to the replaced folder or its workouts, and no DELETE but its workouts from tomorrow",
            )
            val folderBody = Json.parseToJsonElement(writes.first().body).jsonObject
            assertEquals("$NAME (revised ${formatShortDate(today)})", folderBody.getValue("name").jsonPrimitive.content)
            assertEquals("${revisedStart}T00:00:00", folderBody.getValue("start_date_local").jsonPrimitive.content)
            assertEquals(
                53,
                folderBody
                    .getValue("starting_ctl")
                    .jsonPrimitive.content
                    .toInt(),
            )
            assertEquals(
                61,
                folderBody
                    .getValue("starting_atl")
                    .jsonPrimitive.content
                    .toInt(),
            )
            val apply = Json.parseToJsonElement(writes.single { it.method == "PUT" }.body).jsonObject
            assertEquals("$REVISED_ID", apply.getValue("training_plan_id").jsonPrimitive.content)
            assertEquals("$revisedStart", apply.getValue("training_plan_start_date").jsonPrimitive.content)

            // Each written workout on its own date: the replaced one there, renamed and rewritten only where the card says.
            val ops = card.revise.ops.associateBy { it.workoutId }
            val oldByDate = oldWorkouts.associateBy { start.plusDays(checkNotNull(it.day).toLong()) }
            val written = library.workouts.filter { it.folderId == REVISED_ID }
            val writtenByDate = written.associateBy { revisedStart.plusDays(checkNotNull(it.day).toLong()) }
            assertTrue(writtenByDate.keys.all { it > today }, "AC 225: ${writtenByDate.keys}")
            val kept = oldByDate.filter { (date, w) -> date > today && ops[w.id] !is RevisionOp.Remove }
            assertEquals(kept.keys, writtenByDate.keys)
            for ((date, old) in kept) {
                val op = ops[old.id] as RevisionOp.Replace?
                val now = writtenByDate.getValue(date)
                assertEquals(op?.name ?: old.name, now.name, "$date")
                assertEquals(op?.description ?: old.description, now.description, "$date")
            }
            assertTrue(ops.values.any { it is RevisionOp.Remove } && ops.values.any { it is RevisionOp.Replace })

            // The replaced folder reads back as it was, and so does its record.
            assertEquals(oldWorkouts, library.workouts.filter { it.folderId == OLD_ID })
            assertEquals(NAME, library.folders.single { it.id == OLD_ID }.name)
            assertEquals(replacedRecord, store.load().plans.getValue("$OLD_ID"))
        }

    @Test
    fun `availability AC 117 an Away revision writes no workout a deletion left in the folder, and its record holds no deletion`() =
        runTest {
            val library = Library()
            // A workout after the trip, deleted from the calendar while its folder still holds it.
            val deleted = oldWorkouts.first { oldDate(it.id) > awayLast.plusWeeks(1) }
            val removal = DeletedWorkoutRecord("${oldDate(deleted.id)}", OWNER, EVENT_BASE + deleted.id, DeletionState.EVENT_REMOVED)
            storePrefs(replacedRecord.copy(deletedWorkouts = mapOf(deleted.id to removal)))
            val revisions = revisions()
            val context = analyse()
            val card = context.away()
            val ctx = checkNotNull(context.accept)
            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(revisions.acceptAway(card, ctx, OWNER))

            assertIs<CreateResult.Success>(revisions.acceptAway(card, ctx, OWNER, prompt.token))

            val written = library.workouts.filter { it.folderId == REVISED_ID }
            assertTrue(written.none { revisedStart.plusDays(checkNotNull(it.day).toLong()) == oldDate(deleted.id) }, "$written")
            assertEquals(
                emptyMap(),
                store
                    .load()
                    .plans
                    .getValue("$REVISED_ID")
                    .deletedWorkouts,
            )
        }

    @Test
    fun `Away revision omits starting CTL and ATL when wellness and source folder values are unavailable`() =
        runTest {
            Library(startingCtl = null, startingAtl = null)
            storePrefs()
            val revisions = revisions()
            val context = analyse()
            val ctx = checkNotNull(context.accept)
            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(revisions.acceptAway(context.away(), ctx, OWNER))

            assertIs<CreateResult.Success>(revisions.acceptAway(context.away(), ctx, OWNER, prompt.token))

            val body = Json.parseToJsonElement(server.writes().first().body).jsonObject
            assertFalse("starting_ctl" in body)
            assertFalse("starting_atl" in body)
        }

    @Test
    fun `REQUEST 14 before today's run the revised folder holds today's workout and the replace deletes today's old one`() =
        runTest {
            val library = Library()
            check(oldWorkouts.any { oldDate(it.id) == today }) { "a workout is planned today" }
            rested = setOf(today)
            storePrefs()

            val (_, _, result) = accepted(revisions())

            assertIs<CreateResult.Success>(result)
            val folderStart = mondayOnOrBefore(today)
            val written = library.workouts.filter { it.folderId == REVISED_ID }.map { folderStart.plusDays(checkNotNull(it.day).toLong()) }
            assertTrue(today in written && written.all { it >= today }, "$written")
            val ahead = oldWorkouts.filter { oldDate(it.id) >= today }.sortedBy { oldDate(it.id) }
            assertEquals(
                ahead.map {
                    "DELETE /athlete/$OWNER/events/${EVENT_BASE + it.id}"
                },
                server.writes().filter { it.method == "DELETE" }.map { "${it.method} ${it.path}" },
            )
        }

    @Test
    fun `REQUEST 14 once today's run is done today's workout is neither replaced nor deleted, and no earlier day is touched`() =
        runTest {
            val library = Library()
            check(oldWorkouts.any { oldDate(it.id) == today } && firstDay() == tomorrow) { "today's planned run is done" }
            storePrefs()

            val (_, _, result) = accepted(revisions())

            assertIs<CreateResult.Success>(result)
            val written = library.workouts.filter { it.folderId == REVISED_ID }.map { revisedStart.plusDays(checkNotNull(it.day).toLong()) }
            assertTrue(written.all { it > today }, "$written")
            val deleted = server.writes().filter { it.method == "DELETE" }.map { it.path.substringAfterLast('/').toLong() - EVENT_BASE }
            assertTrue(deleted.isNotEmpty() && deleted.all { oldDate(it) > today }, "$deleted")
            assertEquals(replacedDeletes(), server.writes().filter { it.method == "DELETE" }.map { "${it.method} ${it.path}" })
        }

    @Test
    fun `AC 72, 215, 219 a fresh record - copied description, today's basis, rebased down weeks and levels, stretches, moved goal`() =
        runTest {
            val library = Library()
            storePrefs()
            val (context, _, result) = accepted(revisions())
            assertIs<CreateResult.Success>(result)

            val record = store.load().plans.getValue("$REVISED_ID")
            assertEquals(PlanDetailsBlock.descriptionFor(record, null), library.folders.single { it.id == REVISED_ID }.description)
            val shift = 3
            val rebased = { byWeek: Map<Int, Double> -> byWeek.mapKeys { it.key - shift }.filterKeys { it >= 0 } }
            val replacedLevels = checkNotNull(replacedRecord.levels)
            // Tomorrow is a Thursday, so the revised folder opens with a lead-in and its full week 1 is the replaced week 5.
            val revisedWeeks = weekIndexFrom(revisedStart, checkNotNull(plan.spec.raceDate?.toJavaLocalDate()))
            // Each week the card changes keeps the longest run it held, a down week's the larger (AC 220, 221).
            val changed =
                context
                    .away()
                    .revise.ops
                    .map { weekIndexFrom(revisedStart, oldDate(it.workoutId)) }
                    .toSet()
            val changedLongest =
                changed.associateWith { w ->
                    plan.workouts
                        .filter {
                            it.kind != WorkoutKind.RACE &&
                                weekIndexFrom(
                                    revisedStart,
                                    it.date.toJavaLocalDate(),
                                ) == w
                        }.maxOf { it.volume }
                }
            val downLongest = rebased(replacedRecord.replacedLongestRuns)
            assertEquals(
                replacedRecord.copy(
                    folderId = REVISED_ID,
                    requestedStartDate = "$tomorrow",
                    basis = DtoMapping.progressionBasisRecord(checkNotNull(checkNotNull(context.accept).athleteBasis)),
                    goalTimeSec = GOAL_51_00,
                    goalBeforeLayoff = GoalBeforeLayoffRecord("$awayFirst", GOAL_50_00, "$awayLast"),
                    downWeekIndexes = replacedRecord.downWeekIndexes.map { it - shift }.filter { it >= 0 },
                    replacedLongestRuns =
                        (downLongest.keys + changed).associateWith { maxOf(downLongest[it] ?: 0.0, changedLongest[it] ?: 0.0) },
                    replacedVolumes = rebased(replacedRecord.replacedVolumes),
                    stretches = listOf(StretchRecord("$awayFirst", "$awayLast", "UNAVAILABLE")),
                    runCaps = null,
                    // The lead-in, this week's rest, is held whole to this week's level, rising from last week's.
                    levels =
                        WeekLevelsRecord(
                            replacedLevels.weeks[shift],
                            replacedLevels.weeks.drop(shift + 1).take(revisedWeeks),
                            leadIn = replacedLevels.weeks[shift],
                            beforeLeadIn = replacedLevels.weeks[shift - 1],
                        ),
                    revisedFrom = OLD_ID,
                    // The larger of the past-year peak the replaced plan was built under and today's (too-hard COR-1).
                    buildPeakWeek = maxOf(checkNotNull(replacedRecord.buildPeakWeek), context.accept?.athleteBasis?.peakWeek ?: 0.0),
                    // Kept: an Away revision changes only the away weeks, so it is not built anew after any layoff.
                    builtOn = replacedRecord.builtOn,
                ),
                record,
            )
            assertEquals(PlanOrigin.GENERATED, record.origin)
            assertEquals(listOf(shift), replacedRecord.downWeekIndexes, "this week, the revised folder's first, is a down week")
            assertEquals(listOf(0), record.downWeekIndexes)
            assertTrue(weekIndexFrom(revisedStart, awayFirst) in changed, "$changed")
            // AC 219 by calendar week: each revised full week's level is the replaced plan's for the same Monday.
            val levels = checkNotNull(record.levels)
            levels.weeks.forEachIndexed { k, level ->
                val monday = revisedStart.plusWeeks(1L + k)
                assertEquals(replacedLevels.weeks[weekIndexFrom(start, monday)], level, "$monday")
            }
        }

    @Test
    fun `an Away revision of a not-yet-started plan keeps its recorded basis`() =
        runTest {
            today = start.minusDays(1)
            val recordedBasis =
                ProgressionBasis(
                    currentVolume = 14 * METERS_PER_MILE,
                    establishedVolume = 18 * METERS_PER_MILE,
                    recentLongestRun = 5 * METERS_PER_MILE,
                    peakWeek = 24 * METERS_PER_MILE,
                )
            replacedRecord = replacedRecord.copy(basis = DtoMapping.progressionBasisRecord(recordedBasis))
            Library()
            storePrefs()

            val (context, _, result) = accepted(revisions())

            assertIs<CreateResult.Success>(result)
            val written = store.load().plans.getValue("$REVISED_ID")
            assertEquals(replacedRecord.basis, written.basis)
            assertNotEquals(
                context.accept?.athleteBasis?.currentVolume,
                DtoMapping.progressionBasis(checkNotNull(written.basis)).currentVolume,
            )
        }

    /** The discriminating fixture of AC 220/221: today [day] days from the folder start, away Tuesday to Thursday of week 6. */
    private fun shortTrip(day: Int) {
        today = start.plusDays(day.toLong())
        awayFirst = start.plusWeeks(6).plusDays(1)
        awayLast = awayFirst.plusDays(2)
    }

    private val volumeRules = setOf(RuleIds.rule(1), RuleIds.rule(2), RuleIds.rule(5))

    @Test
    fun `AC 219 a record without stored levels gets those recomputed from its own basis, not today's, by calendar week`() =
        runTest {
            Library()
            storePrefs(replacedRecord.copy(levels = null))
            val (context, _, result) = accepted(revisions())
            assertIs<CreateResult.Success>(result)

            val spec = plan.spec
            val step = ProgressionRule.perSessionStep(method.volumeUnit, plan.bands.e.fastSecPerMi)
            val levelsOf = { basis: ProgressionBasis ->
                ProgressionRule.levels(checkNotNull(basis.currentVolume), basis.regainVolume, spec.runsPerWeek, step, spec.fullWeeks)
            }
            val built = levelsOf(DtoMapping.progressionBasis(checkNotNull(replacedRecord.basis)))
            assertNotEquals(built, levelsOf(checkNotNull(context.accept?.athleteBasis)), "today's basis is not the plan's")
            val shift = 3
            val revisedWeeks = weekIndexFrom(revisedStart, checkNotNull(spec.raceDate?.toJavaLocalDate()))
            assertEquals(
                WeekLevelsRecord(built[shift], built.drop(shift + 1).take(revisedWeeks), built[shift], built[shift - 1]),
                store
                    .load()
                    .plans
                    .getValue("$REVISED_ID")
                    .levels,
            )
        }

    @Test
    fun `AC 220 a legacy record with neither levels nor basis accepted midweek holds its lead-in to the replaced week`() =
        runTest {
            shortTrip(WEDNESDAY_OF_WEEK_6)
            val library = Library()
            storePrefs(replacedRecord.copy(levels = null, basis = null))
            val (before, _, result) = accepted(revisions())
            assertIs<CreateResult.Success>(result)
            // A rule 1 card's week: its target's, or a week card's own, which its group id names by its Monday.
            val leadIn = { s: Suggestion ->
                (s.targetDate?.let(::mondayOnOrBefore) ?: s.groupId?.substringAfter('|')?.let(LocalDate::parse)) == revisedStart
            }
            val rule1 = { c: AnalysisContext -> c.suggestions.filter { it.ruleId == RuleIds.rule(1) } }
            assertTrue(rule1(before).any(leadIn), "the replaced plan, walked from today's basis, cuts this week")

            val after = analyse()

            assertEquals(REVISED_ID, after.folderId)
            assertEquals(emptyList(), rule1(after).filter(leadIn).map { it.reason }, "the rest of this week, held to the whole week")
            val record = store.load().plans.getValue("$REVISED_ID")
            val week = weekIndexFrom(start, revisedStart)
            val planned = plan.workouts.filter { it.weekIndex == week && it.kind != WorkoutKind.RACE }.sumOf { it.volume }
            assertEquals(planned, record.levels?.leadIn)
            // Every later week is judged as the record without levels judges it, from its basis.
            storeSharedRecord(library, record.copy(levels = null))
            val unheld = analyse()
            assertTrue(rule1(unheld).any(leadIn), "without them the lead-in is held to a share of full week 1, and cut")
            assertEquals(rule1(unheld).filterNot(leadIn).map { it.reason }, rule1(after).filterNot(leadIn).map { it.reason })
        }

    @Test
    fun `AC 72 the record keeps the replaced stretches touching the revised folder or, for an away one, its return window`() {
        val first = revisedStart
        val stretch = { from: LocalDate, to: LocalDate, availability: String -> StretchRecord("$from", "$to", availability) }
        // A 6-day trip ending two days before the folder, whose 6-day window reaches into it, and a LIMITED day on its start.
        val windowIn = stretch(first.minusDays(7), first.minusDays(2), "UNAVAILABLE")
        val onStart = stretch(first, first, "LIMITED")
        val later = stretch(tomorrow.plusDays(2), tomorrow.plusDays(2), "LIMITED")
        // Wholly before the folder: a 2-day trip, with no window, a 1-day one and a LIMITED day.
        val before =
            listOf(
                stretch(first.minusDays(3), first.minusDays(2), "UNAVAILABLE"),
                stretch(first.minusDays(1), first.minusDays(1), "UNAVAILABLE"),
                stretch(first.minusDays(1), first.minusDays(1), "LIMITED"),
            )
        val replaced = replacedRecord.copy(stretches = before + windowIn + onStart + later)
        val analysed =
            WorkoutClassifier.classify(
                FolderSnapshot(OLD_ID, NAME, start),
                oldWorkouts.map(DtoMapping::workout),
                method,
                plan.spec.raceDate,
                requestedStartDate = plan.spec.startDate,
            )
        val accepted = SuggestionAction.ReviseForAway(DateStretch(awayFirst, awayLast), emptyList(), null)
        // The revised folder runs through this workout's day.
        val lastRun = listOf(FolderWorkout(7, first.plusWeeks(1).toKotlinLocalDate(), "Easy", "- E 3mi"))

        val record =
            RevisionService.revisedRecord(replaced, analysed, REVISED_ID, first, tomorrow, today, lastRun, accepted, null, 5, OWNER, OWNER)

        assertEquals(listOf(windowIn, onStart, later, StretchRecord("$awayFirst", "$awayLast", "UNAVAILABLE")), record.stretches)
    }

    @Test
    fun `too-hard COR-1 an Away revision and a shift keep the larger of the replaced build peak and today's, a legacy record none`() {
        val analysed =
            WorkoutClassifier.classify(
                FolderSnapshot(OLD_ID, NAME, start),
                oldWorkouts.map(DtoMapping::workout),
                method,
                plan.spec.raceDate,
                requestedStartDate = plan.spec.startDate,
            )
        val accepted = SuggestionAction.ReviseForAway(DateStretch(awayFirst, awayLast), emptyList(), null)
        val lastRun = listOf(FolderWorkout(7, revisedStart.plusWeeks(1).toKotlinLocalDate(), "Easy", "- E 3mi"))
        val today = { peak: Double? -> ProgressionBasis(currentVolume = 20_000.0, peakWeek = peak) }
        val revised = { replaced: PlanRecord, basis: ProgressionBasis ->
            RevisionService
                .revisedRecord(
                    replaced,
                    analysed,
                    REVISED_ID,
                    revisedStart,
                    tomorrow,
                    this.today,
                    lastRun,
                    accepted,
                    basis,
                    5,
                    OWNER,
                    OWNER,
                ).buildPeakWeek
        }
        val shifted = { replaced: PlanRecord, basis: ProgressionBasis ->
            val proposal =
                RealignProposal(
                    realigned = RealignedPlan.Shifted(analysed),
                    intent = DtoMapping.planIntent(replaced),
                    diff = emptyList(),
                    failingChecks = emptyList(),
                    options = listOf(RealignOption.REBUILD, RealignOption.SHIFT_LATER),
                    option = RealignOption.SHIFT_LATER,
                    raceDate = null,
                    notes = emptyList(),
                    goal = null,
                    layoff = null,
                    basis = basis,
                )
            RevisionService.shiftedRecord(replaced, proposal, REVISED_ID, OWNER, OWNER).buildPeakWeek
        }

        for (record in listOf(revised, shifted)) {
            assertEquals(60_000.0, record(replacedRecord.copy(buildPeakWeek = 60_000.0), today(40_000.0)), "the replaced plan's")
            assertEquals(70_000.0, record(replacedRecord.copy(buildPeakWeek = 60_000.0), today(70_000.0)), "today's")
            assertEquals(60_000.0, record(replacedRecord.copy(buildPeakWeek = 60_000.0), today(null)), "no peak today")
            assertNull(record(replacedRecord.copy(buildPeakWeek = null), today(70_000.0)), "a legacy record stays one")
        }
    }

    @Test
    fun `AC 73, 221 the 14-day trip's revised plan gives no Away card and no rule 1, 2 or 5 suggestion`() =
        runTest {
            Library()
            storePrefs()
            val (before, _, result) = accepted(revisions())
            assertIs<CreateResult.Success>(result)

            val after = analyse()

            assertEquals(REVISED_ID, after.folderId)
            assertTrue(after.suggestions.none { it.ruleId == RuleIds.AWAY }, "AC 73: ${after.suggestions}")
            assertEquals(
                emptyList(),
                before.suggestions.filter { it.ruleId in volumeRules }.map { it.reason },
                "the replaced plan, followed",
            )
            assertEquals(emptyList(), after.suggestions.filter { it.ruleId in volumeRules }.map { it.reason }, "AC 221")
        }

    @Test
    fun `AC 220, 221 a 13-week plan whose 14-day trip's return runs into the week before the peak gives no rule 1 suggestion`() =
        runTest {
            // A 13-week marathon peaks in week 10, as every 13-week race plan did before tapers followed the distance.
            // Away weeks 6 and 7: the return window takes week 8, a down week, and the start of week 9, whose long run
            // the peak's was built from, so the card shortens the run the peak's long run steps up from.
            useRacePlan(13, MARATHON_M)
            check(plan.spec.peakWeekIndex == 9)
            Library()
            storePrefs()
            val (before, _, result) = accepted(revisions())
            assertIs<CreateResult.Success>(result)
            val record = store.load().plans.getValue("$REVISED_ID")
            val after = analyse()

            assertEquals(REVISED_ID, after.folderId)
            assertEquals(
                emptyList(),
                before.suggestions.filter { it.ruleId in volumeRules }.map { it.reason },
                "the replaced plan, followed",
            )
            // The week before the peak keeps the longest run it held before the card: 13.7 mi, Daniels' 150-minute Upper-band
            // cap at this runner's easy pace ([DanielsBands]).
            val weekBeforePeak = weekIndexFrom(revisedStart, start.plusWeeks(8))
            assertEquals(13.7 * METERS_PER_MILE, assertNotNull(record.replacedLongestRuns[weekBeforePeak]), 0.05 * METERS_PER_MILE)
            assertEquals(emptyList(), after.suggestions.filter { it.ruleId in volumeRules }.map { it.reason }, "AC 221")
        }

    /**
     * Accepted on each weekday Monday to Saturday of the week after the down week and of the week after that (weeks 5
     * and 6, outside down weeks), a 3-day trip in week 7 leaves the build weeks 8 and 9 judged against the stored levels,
     * and the revised folder's lead-in, the rest of this week, judged as the replaced plan judged the week.
     */
    @ParameterizedTest
    @ValueSource(ints = [28, 29, 30, 31, 32, 33, 35, 36, 37, 38, 39, 40])
    fun `AC 73, 220, 221 accepted on any weekday, the revised plan gives no Away card and no rule 1, 2 or 5 suggestion`(day: Int) =
        runTest {
            shortTrip(day)
            Library()
            storePrefs()
            val (before, _, result) = accepted(revisions())
            assertIs<CreateResult.Success>(result)

            val after = analyse()

            assertEquals(REVISED_ID, after.folderId)
            assertTrue(after.suggestions.none { it.ruleId == RuleIds.AWAY }, "AC 73: ${after.suggestions}")
            assertEquals(
                emptyList(),
                before.suggestions.filter { it.ruleId in volumeRules }.map { it.reason },
                "the replaced plan, followed",
            )
            assertEquals(emptyList(), after.suggestions.filter { it.ruleId in volumeRules }.map { it.reason }, "AC 221 on $today")
            val record = store.load().plans.getValue("$REVISED_ID")
            // The down week ended the Sunday before week 5's Monday: kept as week -1, so week 0 stays the week after it.
            if (mondayOnOrBefore(tomorrow) == start.plusWeeks(4)) assertTrue(-1 in record.downWeekIndexes, "${record.downWeekIndexes}")
        }

    @Test
    fun `the 3-day trip's revised plan held to the replaced plan's levels un-rebased gets rule 1 cuts, so the fixture discriminates`() =
        runTest {
            shortTrip(WEDNESDAY_OF_WEEK_6)
            val library = Library()
            storePrefs()
            assertIs<CreateResult.Success>(accepted(revisions()).third)
            val record = store.load().plans.getValue("$REVISED_ID")
            val rule1 = { analysis: AnalysisContext -> analysis.suggestions.filter { it.ruleId == RuleIds.rule(1) } }

            storeSharedRecord(library, record.copy(levels = replacedRecord.levels))
            assertTrue(rule1(analyse()).isNotEmpty(), "un-rebased levels flag the build weeks")
            storeSharedRecord(library, record)
            assertEquals(emptyList(), rule1(analyse()).map { it.reason })
        }

    @Test
    fun `AC 220 under a lower ceiling the revised plan's unchanged weeks get exactly the replaced plan's rule 1 cuts`() =
        runTest {
            shortTrip(WEDNESDAY_OF_WEEK_6)
            val library = Library()
            storePrefs()
            // Under four fifths of the peak, after the card's stretch and window, and under the weeks before them.
            val ceiling = plan.weeks[PEAK_WEEK].volume * 0.8 - 2 * METERS_PER_MILE
            storeSharedRecord(
                library,
                replacedRecord.copy(volumeCeilingMeters = ceiling, volumeCeilingMetersConfigured = true),
            )
            val (before, _, result) = accepted(revisions())
            assertIs<CreateResult.Success>(result)
            val changedWeeks =
                before
                    .away()
                    .revise.ops
                    .map { op -> mondayOnOrBefore(oldDate(op.workoutId)) }
                    .toSet()

            val after = analyse()

            // Each run a week card cuts by its date and the volume it leaves, and each week card with nothing to cut by its
            // week, in the weeks the Away card left as they were and from tomorrow, which is all the revised plan holds.
            fun cuts(context: AnalysisContext): Set<Pair<LocalDate?, Any?>> =
                context.suggestions
                    .filter { it.ruleId == RuleIds.rule(1) }
                    .flatMap { s ->
                        if (s.weekEdits.isEmpty()) {
                            listOf(null to s.groupId)
                        } else {
                            s.weekEdits.map {
                                it.date.toJavaLocalDate() to
                                    it.volumeAfter
                            }
                        }
                    }.filter { (date, _) -> date == null || (date > today && mondayOnOrBefore(date) !in changedWeeks) }
                    .filterNot { (_, key) -> key is String && LocalDate.parse(key.substringAfter('|')) in changedWeeks }
                    .toSet()
            assertTrue(cuts(before).any { it.first != null }, "the ceiling cuts some week of the replaced plan")
            // The lead-in holds only the rest of this week, so it is cut no more than the whole week was.
            val leadIn = { c: Pair<LocalDate?, Any?> -> c.first?.let { mondayOnOrBefore(it) == revisedStart } == true }
            assertEquals(cuts(before).filterNot(leadIn), cuts(after).filterNot(leadIn))
            assertTrue(cuts(before).filter(leadIn).containsAll(cuts(after).filter(leadIn)), "${cuts(after)}")
        }

    @Test
    fun `two short trips in consecutive weeks accepted one after the other write revisions that verify, as rule 2 judges them`() =
        runTest {
            // Sunday of the down week; away Monday and Tuesday of each of the next two weeks but one.
            today = start.plusWeeks(3).plusDays(6)
            val trips = listOf(start.plusWeeks(5), start.plusWeeks(6)).map { DateStretch(it, it.plusDays(1)) }
            Library()
            storePrefs(periods = trips.map { AwayPeriodRecord("${it.first}", "${it.last}") })
            val revisions = revisions()

            for ((i, trip) in trips.withIndex()) {
                val context = analyse()
                val card = context.suggestions.single { it.ruleId == RuleIds.AWAY && it.revise.stretch == trip }
                val ctx = checkNotNull(context.accept)
                val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(revisions.acceptAway(card, ctx, OWNER))
                val result = revisions.acceptAway(card, ctx, OWNER, prompt.token)

                val success = assertIs<CreateResult.Success>(result, "trip $i")
                assertTrue(success.report.passed, "trip $i: ${success.report}")
                assertTrue(analyse().suggestions.none { it.ruleId == RuleIds.rule(2) }, "trip $i")
            }
        }

    /** A deviation accepted for the replaced folder's workout [id] on its date. */
    private fun deviationOf(
        id: Long,
        label: String,
    ) = AcceptedDeviationRecord(id, "${oldDate(id)}", label, null, "Reason for $id")

    @Test
    fun `move AC 147 and 150 an Away revision carries an unchanged session's deviation to its new id, drops and lists a changed one's`() =
        runTest {
            val library = Library()
            storePrefs()
            revisions()
            val ops =
                analyse()
                    .away()
                    .revise.ops
                    .map { it.workoutId }
                    .toSet()
            val changed = oldWorkouts.first { it.id in ops }
            val unchanged = oldWorkouts.first { it.id !in ops && oldDate(it.id) >= firstDay() }
            val kept = deviationOf(unchanged.id, "Back-to-back hard days")
            // Not an unavailable or limited day, which would keep the card from changing it (AC 123).
            val dropped = deviationOf(changed.id, "Down week")
            // The replaced folder's moves name its own ids, which the revised folder never holds.
            storePrefs(
                replacedRecord.copy(
                    acceptedDeviations = listOf(kept, dropped),
                    movedWorkouts = mapOf(unchanged.id to "${oldDate(unchanged.id)}"),
                    movedEvents = mapOf(EVENT_BASE + unchanged.id to MovedEventRecord(unchanged.id, OWNER)),
                ),
            )

            val (context, _, result) = accepted(revisions())

            assertIs<CreateResult.Success>(result)
            assertTrue("Dropped accepted deviation: Down week — Reason for ${changed.id}" in awayCardNotes(context.away()))
            assertTrue(awayCardNotes(context.away()).none { "Back-to-back" in it })
            val newId =
                library.workouts
                    .single { it.folderId == REVISED_ID && revisedStart.plusDays(checkNotNull(it.day).toLong()) == oldDate(unchanged.id) }
                    .id
            val record = store.load().plans.getValue("$REVISED_ID")
            assertEquals(listOf(kept.copy(workoutId = newId)), record.acceptedDeviations)
            assertTrue(record.movedWorkouts.isEmpty() && record.movedEvents.isEmpty(), "$record")
        }

    @Test
    fun `move C COR-2 an Away revision carries a deviation's rule targets to their sessions' new ids`() =
        runTest {
            val library = Library()
            storePrefs()
            revisions()
            val ops =
                analyse()
                    .away()
                    .revise.ops
                    .map { it.workoutId }
                    .toSet()
            val (unchanged, target) = oldWorkouts.filter { it.id !in ops && oldDate(it.id) >= firstDay() }.take(2)
            val kept =
                deviationOf(unchanged.id, "Long run within its share of each week").copy(
                    targets =
                        mapOf(
                            target.id to "${oldDate(target.id)}",
                        ),
                )
            storePrefs(replacedRecord.copy(acceptedDeviations = listOf(kept)))

            val (_, _, result) = accepted(revisions())

            assertIs<CreateResult.Success>(result)
            val newId = { old: Long ->
                library.workouts
                    .single { it.folderId == REVISED_ID && revisedStart.plusDays(checkNotNull(it.day).toLong()) == oldDate(old) }
                    .id
            }
            assertEquals(
                listOf(kept.copy(workoutId = newId(unchanged.id), targets = mapOf(newId(target.id) to "${oldDate(target.id)}"))),
                store
                    .load()
                    .plans
                    .getValue("$REVISED_ID")
                    .acceptedDeviations,
            )
        }

    @Test
    fun `AC 70 a taken revised name gets the first free number, and an advisory card or a write in flight writes nothing`() =
        runTest {
            val library = Library()
            library.folders += FolderDto(TAKEN_ID, "$NAME (revised ${formatShortDate(today)})", "PLAN", "${start}T00:00:00", OWNER)
            library.folders += FolderDto(TAKEN_ID + 1, "$NAME (revised ${formatShortDate(today)}) 2", "PLAN", "${start}T00:00:00", OWNER)
            storePrefs()
            val revisions = revisions()
            val context = analyse()
            val ctx = checkNotNull(context.accept)

            // An advisory card is never written, whatever its context (AC 75).
            assertEquals(
                CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, RevisionService.ADVISORY),
                revisions.acceptAway(context.away().copy(writable = false), ctx, OWNER, confirmedFor(OLD_ID)),
            )
            // A write in flight for the athlete: Busy, nothing sent.
            val busy = session.writes.runOrBusy(OWNER, null) { revisions.acceptAway(context.away(), ctx, OWNER, confirmedFor(OLD_ID)) }
            assertEquals(CreateResult.Busy, busy)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")

            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(revisions.acceptAway(context.away(), ctx, OWNER))
            assertIs<CreateResult.Success>(revisions.acceptAway(context.away(), ctx, OWNER, prompt.token))
            assertEquals("$NAME (revised ${formatShortDate(today)}) 3", library.folders.last().name)
        }

    /** What changes after the analysis and before Accept: each makes the Accept a preflight failure that writes nothing. */
    enum class StaleChange { WORKOUT_RENAMED, FOLDER_START_MOVED, SETTINGS_CHANGED, RECORD_CHANGED, FOLDER_GONE }

    @ParameterizedTest
    @EnumSource(StaleChange::class)
    fun `a plan, setting or record changed since the analysis is a preflight failure with no write`(change: StaleChange) =
        runTest {
            val library = Library()
            storePrefs()
            val revisions = revisions()
            val context = analyse()
            val prompt =
                assertIs<CreateResult.NeedsReplaceConfirmation>(revisions.acceptAway(context.away(), checkNotNull(context.accept), OWNER))

            when (change) {
                StaleChange.WORKOUT_RENAMED -> library.workouts[0] = library.workouts[0].copy(name = "Renamed")
                StaleChange.FOLDER_START_MOVED ->
                    library.folders[0] =
                        library.folders[0].copy(startDateLocal = "${start.plusWeeks(1)}T00:00:00")
                StaleChange.SETTINGS_CHANGED ->
                    store.update { p -> p.withAthlete(OWNER) { it.copy(volumeCeilingMeters = 40 * METERS_PER_MILE) } }
                StaleChange.RECORD_CHANGED ->
                    store.update {
                        it.copy(
                            plans =
                                it.plans + ("$OLD_ID" to replacedRecord.copy(goalTimeSec = 2990)),
                        )
                    }
                StaleChange.FOLDER_GONE -> library.folders.removeAt(0)
            }

            assertEquals(
                CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, RevisionService.CHANGED),
                revisions.acceptAway(
                    context.away(),
                    checkNotNull(context.accept),
                    OWNER,
                    prompt.token,
                ),
            )
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `an edit accepted while the revision reads its inputs makes it stale, since it checks them under the write lock`() =
        runTest {
            val library = Library()
            storePrefs()
            // A ceiling under the plan's later weeks, so the analysis has writable rule 1 cuts beside the Away card.
            storeSharedRecord(
                library,
                replacedRecord.copy(
                    volumeCeilingMeters = plan.weeks[FIRST_TAPER_WEEK].volume,
                    volumeCeilingMetersConfigured = true,
                ),
            )
            val revisions = revisions()
            val context = analyse()
            val ctx = checkNotNull(context.accept)
            val cut = context.suggestions.first { it.ruleId == RuleIds.rule(1) && it.writable }
            val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(revisions.acceptAway(context.away(), ctx, OWNER))
            val hold = Hold()
            heldTrainingPlan = hold

            val revision = async { revisions.acceptAway(context.away(), ctx, OWNER, prompt.token) }
            hold.reached.await()
            val edit = AcceptService(session, VerificationRunner(session)).accept(cut, ctx, OWNER)
            assertTrue(edit is AcceptResult.Success || edit is AcceptResult.VerificationFailed, "$edit")
            hold.release.complete(Unit)

            assertEquals(CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, RevisionService.CHANGED), revision.await())
            assertTrue(server.writes().none { it.method == "POST" }, "${server.writes()}")
        }

    @Test
    fun `a folder that is not the applied plan gets an advisory Away card, and its revision is refused (AC 61, 69)`() =
        runTest {
            val library = Library()
            library.folders += FolderDto(SPARE_ID, "Other plan", "PLAN", "${start}T00:00:00", OWNER)
            library.applied = SPARE_ID
            storePrefs()
            val revisions = revisions()

            val context = AnalysisService(session).analyse(OLD_ID, null)
            val card = context.away()

            assertFalse(card.writable)
            assertEquals(Revisable.NOT_APPLIED.reason, card.advisoryReason)
            val forced = card.copy(writable = true)
            val ctx = checkNotNull(context.accept)
            val refused = CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, PlanWriter.NOT_APPLIED)
            assertEquals(refused, revisions.acceptAway(forced, ctx, OWNER))
            assertEquals(refused, revisions.acceptAway(forced, ctx, OWNER, confirmedFor(SPARE_ID)))
            // With no plan applied at all, there is nothing to replace, so no prompt and nothing written either.
            library.applied = null
            assertEquals(refused, revisions.acceptAway(forced, ctx, OWNER))
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `a record naming another athlete or owner gets an advisory Away card, and its revision is refused (AC 61)`() =
        runTest {
            Library()
            for (record in listOf(replacedRecord.copy(athleteId = "i900072"), replacedRecord.copy(ownerId = "i900072"))) {
                storePrefs(record)
                val revisions = revisions()
                val context = analyse()
                val card = context.away()

                assertFalse(card.writable)
                assertEquals(Revisable.OTHER_ATHLETE.reason, card.advisoryReason)
                assertEquals(
                    CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, RevisionService.OTHER_ATHLETE),
                    revisions.acceptAway(card.copy(writable = true), checkNotNull(context.accept), OWNER, confirmedFor(OLD_ID)),
                )
            }
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `after an Accept the replaced folder's Away card cannot be accepted again, and the revised record names this athlete`() =
        runTest {
            Library()
            storePrefs()
            val revisions = revisions()
            val (before, _, result) = accepted(revisions)
            assertIs<CreateResult.Success>(result)
            val written = server.writes().size

            val old = AnalysisService(session).analyse(OLD_ID, null)
            val card = old.away()

            assertFalse(card.writable, "the old folder is no longer applied")
            // The same card, but not the applied plan's, so it offers no Realign either (AC 77, 133).
            assertEquals(before.away().revise.copy(realignOffered = false), card.revise)
            assertEquals(
                CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, PlanWriter.NOT_APPLIED),
                revisions.acceptAway(card.copy(writable = true), checkNotNull(old.accept), OWNER, confirmedFor(REVISED_ID)),
            )
            assertEquals(written, server.writes().size)
            val record = store.load().plans.getValue("$REVISED_ID")
            assertEquals(OWNER to OWNER, record.athleteId to record.ownerId)
        }

    @Test
    fun `AC 75 an external plan's Away card is advisory`() =
        runTest {
            Library()
            storePrefs(replacedRecord.copy(origin = PlanOrigin.EXTERNAL))
            revisions()

            val card = analyse().away()
            assertFalse(card.writable)
            assertEquals(Revisable.NOT_BUILT_HERE.reason, card.advisoryReason)
        }

    @Test
    fun `folders start on the Monday on or before tomorrow, Manual check M1's result, and keep each workout's date`() {
        val wednesday = LocalDate.of(2027, 3, 31)
        val sunday = LocalDate.of(2027, 4, 4)
        assertEquals(LocalDate.of(2027, 3, 29), mondayOnOrBefore(wednesday.plusDays(1)))
        assertEquals(LocalDate.of(2027, 4, 5), mondayOnOrBefore(sunday.plusDays(1)))

        val workout = { id: Long, date: LocalDate -> PlanWorkout(id, OLD_ID, 0, "Run $id", "text $id", null) to date }
        val dated =
            listOf(
                workout(1, wednesday),
                workout(2, wednesday.plusDays(1)),
                workout(3, wednesday.plusDays(2)),
                workout(4, wednesday.plusDays(3)),
            )
        val ops = listOf(RevisionOp.Remove(2), RevisionOp.Replace(3, "Easy 3.0 mi", "- easy 3mi"))
        assertEquals(
            listOf(
                FolderWorkout(1, wednesday.plusDays(2).toKotlinLocalDate(), "Easy 3.0 mi", "- easy 3mi"),
                FolderWorkout(2, wednesday.plusDays(3).toKotlinLocalDate(), "Run 4", "text 4"),
            ),
            PlanRevision.workouts(
                dated.map { (workout, date) -> workout to date.toKotlinLocalDate() },
                ops,
                wednesday.toKotlinLocalDate(),
                wednesday.plusDays(1).toKotlinLocalDate(),
            ),
        )
        assertEquals(
            "Spring (revised Wed 31 Mar) 3",
            RevisionNames.name(
                "Spring",
                "revised",
                wednesday.toKotlinLocalDate(),
                setOf("Spring (revised Wed 31 Mar)", "Spring (revised Wed 31 Mar) 2"),
            ),
        )
        assertEquals("Spring (revised Wed 31 Mar)", RevisionNames.name("Spring", "revised", wednesday.toKotlinLocalDate(), setOf("Spring")))
    }

    @Test
    fun `SPEC AC 69 an Away card shows what Apply replaces, read with the analysis, and Apply writes it at once, then analyses again`() =
        runTest {
            Library()
            storePrefs()
            val holder = holder()
            holder.analyse().join()
            val read = assertNotNull(holder.state.value.replace)
            val shown = assertNotNull(read.prompt, "read with the analysis")
            assertEquals(OWNER, read.athleteId)
            assertFalse(read.changed)
            assertEquals(NAME, shown.info.currentPlanName)
            assertEquals(replacedDeletes().size, shown.info.futureWorkoutEventCount)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")

            holder.accept(assertNotNull(holder.state.value.context).away()).join()

            assertIs<CreateResult.Success>(holder.state.value.revision)
            assertEquals(shown.info, holder.state.value.replaced, "the receipt names what the card showed it replaces")
            assertEquals(replacedDeletes(), server.writes().filter { it.method == "DELETE" }.map { "DELETE ${it.path}" })
            assertEquals(
                REVISED_ID,
                holder.state.value.context
                    ?.folderId,
                "analysed again, on the applied revised plan",
            )
            assertTrue(
                holder.state.value.context!!
                    .suggestions
                    .none { it.ruleId == RuleIds.AWAY },
            )
        }

    @Test
    fun `SPEC AC 69 a calendar changed since the card was shown writes nothing, updates the card with a note, and Apply again writes`() =
        runTest {
            val library = Library()
            storePrefs()
            val holder = holder()
            holder.analyse().join()
            val shown =
                assertNotNull(
                    holder.state.value.replace
                        ?.prompt,
                )
            val card = assertNotNull(holder.state.value.context).away()
            // One of the replaced plan's planned workouts is removed from the calendar elsewhere.
            val gone = replacedDeletes().first().substringAfterLast('/').toLong()
            library.deletedEvents += gone

            holder.accept(card).join()

            assertTrue(server.writes().isEmpty(), "${server.writes()}")
            assertNull(holder.state.value.revision)
            val updated = assertNotNull(holder.state.value.replace)
            assertTrue(updated.changed)
            val fresh = assertNotNull(updated.prompt)
            assertEquals(shown.info.futureWorkoutEventCount - 1, fresh.info.futureWorkoutEventCount)
            assertFalse(gone in fresh.token.eventIds)
            testScheduler.runCurrent()

            holder.accept(card).join()

            assertIs<CreateResult.Success>(holder.state.value.revision)
            assertEquals(fresh.info, holder.state.value.replaced)
            assertEquals(
                replacedDeletes().drop(1),
                server.writes().filter { it.method == "DELETE" }.map { "DELETE ${it.path}" },
            )
        }

    @Test
    fun `a late calendar changed reread cannot replace the analysis while its revision holds the write lock`() =
        runTest {
            val library = Library()
            library.folders += FolderDto(SPARE_ID, "Other plan", "PLAN", "${start}T00:00:00", OWNER)
            storePrefs()
            val holder = holder()
            holder.analyse().join()
            val initial = assertNotNull(holder.state.value.context)
            val card = initial.away()
            val shown =
                assertNotNull(
                    holder.state.value.replace
                        ?.prompt,
                )
            assertEquals(NAME, shown.info.currentPlanName)
            assertEquals(replacedDeletes().size, shown.info.futureWorkoutEventCount)

            // Hold the replacement read while an attempted folder selection meets the revision's write lock.
            library.deletedEvents += replacedDeletes().first().substringAfterLast('/').toLong()
            val hold = Hold()
            heldTrainingPlan = hold
            val applying = async { holder.accept(card).join() }
            hold.reached.await()
            testScheduler.runCurrent()
            assertTrue(holder.state.value.writing)

            holder.selectFolder(SPARE_ID).join()
            assertEquals(
                OLD_ID,
                holder.state.value.context
                    ?.folderId,
            )
            assertEquals(OLD_ID, holder.state.value.selectedFolderId)

            hold.release.complete(Unit)
            applying.await()

            assertEquals(
                OLD_ID,
                holder.state.value.context
                    ?.folderId,
            )
            assertTrue(
                holder.state.value.replace
                    ?.changed == true,
            )
            assertNull(holder.state.value.revision)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `SPEC AC 69 an athlete switch voids the card's read, so Apply on the card shown before writes nothing`() =
        runTest {
            Library()
            storePrefs()
            val holder = holder(listOf(OWNER, COACHED))
            holder.analyse().join()
            val card = assertNotNull(holder.state.value.context).away()
            assertNotNull(
                holder.state.value.replace
                    ?.applying(OWNER),
            )
            assertNull(
                holder.state.value.replace
                    ?.applying(COACHED),
                "a read stands for the athlete it was read for",
            )

            session.select(COACHED)
            // Applied before the holder hears of the switch: the read was made for the athlete selected before.
            holder.accept(card).join()
            testScheduler.runCurrent()

            assertNull(holder.state.value.replace)
            holder.accept(card).join()
            testScheduler.runCurrent()
            assertNull(holder.state.value.revision)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `SPEC AC 69 a calendar that couldn't be read leaves the Away card's Apply off, and it writes nothing`() =
        runTest {
            val library = Library()
            storePrefs()
            library.failReplaceRead = true
            val holder = holder()
            holder.analyse().join()
            val card = assertNotNull(holder.state.value.context).away()
            assertTrue(card.writable)
            val read = assertNotNull(holder.state.value.replace)
            assertNull(read.prompt, "fails closed")

            holder.accept(card).join()
            testScheduler.runCurrent()

            assertNull(holder.state.value.revision)
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `a revision found stale at its Apply shows the refusal and analyses again`() =
        runTest {
            val library = Library()
            storePrefs()
            val holder = holder()
            holder.analyse().join()
            val card =
                holder.state.value.context!!
                    .away()

            library.workouts[0] = library.workouts[0].copy(name = "Renamed")
            holder.accept(card).join()

            assertEquals(CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, RevisionService.CHANGED), holder.state.value.revision)
            assertEquals(
                "Renamed",
                holder.state.value.context
                    ?.accept
                    ?.analysedWorkouts
                    ?.first()
                    ?.name,
                "analysed again",
            )
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    @Test
    fun `rejecting an Away card stores its fingerprint and changes no goal (AC 78, 215)`() =
        runTest {
            Library()
            storePrefs()
            val holder = holder()
            holder.analyse().join()

            holder
                .reject(
                    holder.state.value.context!!
                        .away(),
                ).join()

            assertEquals(
                GOAL_50_00,
                store
                    .load()
                    .plans
                    .getValue("$OLD_ID")
                    .goalTimeSec,
            )
            holder.analyse().join()
            assertTrue(
                holder.state.value.context!!
                    .suggestions
                    .none { it.ruleId == RuleIds.AWAY },
            )
            assertTrue(server.writes().isEmpty())
        }

    /**
     * Today on Wednesday of week 4, after a 10-day layoff from Friday of week 2 through Monday of week 4, with a 3-day
     * trip ahead in week 9, which the realigned plan is built around.
     */
    private fun layoff() {
        today = start.plusWeeks(4).plusDays(2)
        missed = DateStretch(start.plusWeeks(2).plusDays(4), start.plusWeeks(4))
        awayFirst = start.plusWeeks(9).plusDays(1)
        awayLast = awayFirst.plusDays(2)
    }

    /** A 25:00 5K entered by hand a week ago: the fitness anchor a realigned plan is paced from (SPEC AC 134). */
    private fun storeAnchor() =
        store.update {
            it.withAthlete(
                OWNER,
            ) { s -> s.copy(manualRaceResults = listOf(ManualRaceRecord("${today.minusWeeks(1)}", FIVE_K_M, FIVE_K_SEC))) }
        }

    private fun AnalysisContext.realignCard(): Suggestion = suggestions.single { it.ruleId == RuleIds.REALIGN }

    private val Suggestion.proposal: RealignProposal get() = (action as SuggestionAction.Realign).proposal

    /** [proposal] with the docs intervals.icu parses from its generated workout texts registered. */
    private fun known(proposal: RealignProposal): RealignProposal {
        proposal.plan?.workouts?.forEach { knownDocs[it.description] = WorkoutDocDto(steps = it.steps.map(::stepDto)) }
        return proposal
    }

    /** Accepts [proposal] of [context]: the replace prompt, then the confirmed write. */
    private suspend fun realigned(
        revisions: RevisionService,
        context: AnalysisContext,
        proposal: RealignProposal = context.realignCard().proposal,
    ): Pair<CreateResult.NeedsReplaceConfirmation, CreateResult> {
        val ctx = checkNotNull(context.accept)
        known(proposal)
        val prompt = assertIs<CreateResult.NeedsReplaceConfirmation>(revisions.acceptRealign(proposal, ctx, OWNER))
        return prompt to revisions.acceptRealign(proposal, ctx, OWNER, prompt.token)
    }

    @Test
    fun `AC 146, 71, 225 Realign Accept writes exactly the proposed workouts in a realigned folder and replaces the old ones`() =
        runTest {
            layoff()
            val library = Library(wellnessBody = """[{"id":"$today","ctl":72.0,"atl":81.0}]""")
            val sharedCeiling = checkNotNull(replacedRecord.peakCeiling)
            replacedRecord =
                replacedRecord.copy(
                    volumeCeilingMeters = sharedCeiling,
                    volumeCeilingMetersConfigured = true,
                )
            storePrefs()
            storeAnchor()
            val revisions = revisions()
            val context = analyse()
            val card = context.realignCard()
            assertTrue(card.writable, "${card.proposal.failingChecks} ${card.proposal.notes}")
            val proposed = checkNotNull(card.proposal.plan)
            val expectedStart =
                FitnessProjection.startingValues(
                    listOf(
                        WellnessRecord(
                            today.toKotlinLocalDate(),
                            mapOf("ctl" to 72.0, "atl" to 81.0),
                        ),
                    ),
                    today.toKotlinLocalDate(),
                    proposed.spec.startDate,
                )

            val prompt = revisions.acceptRealign(card.proposal, checkNotNull(context.accept), OWNER)
            assertEquals(OLD_ID, assertIs<CreateResult.NeedsReplaceConfirmation>(prompt).token.planId)
            assertTrue(server.writes().isEmpty(), "nothing before the prompt is confirmed: ${server.writes()}")

            val success = assertIs<CreateResult.Success>(realigned(revisions, context).second)

            assertTrue(success.report.passed, "${success.report}")
            val writes = server.writes()
            assertEquals(
                listOf("POST /athlete/$OWNER/folders") + List(proposed.workouts.size) { "POST /athlete/$OWNER/workouts" } +
                    "PUT /athlete/$OWNER/training-plan" + replacedDeletes(),
                writes.map { "${it.method} ${it.path}" },
                "no PUT to the replaced folder or its workouts, and no DELETE but its workouts from tomorrow",
            )
            val folderBody = Json.parseToJsonElement(writes.first().body).jsonObject
            assertEquals("$NAME (realigned ${formatShortDate(today)})", folderBody.getValue("name").jsonPrimitive.content)
            assertEquals("${revisedStart}T00:00:00", folderBody.getValue("start_date_local").jsonPrimitive.content)
            assertEquals(
                expectedStart.fitness.roundToInt(),
                folderBody
                    .getValue("starting_ctl")
                    .jsonPrimitive.content
                    .toInt(),
            )
            assertEquals(
                expectedStart.fatigue.roundToInt(),
                folderBody
                    .getValue("starting_atl")
                    .jsonPrimitive.content
                    .toInt(),
            )
            val shared =
                assertIs<PlanDetailsRead.Found>(
                    PlanDetailsBlock.read(folderBody.getValue("description").jsonPrimitive.content, OWNER, OWNER, REVISED_ID),
                ).record
            assertEquals(sharedCeiling, shared.volumeCeilingMeters)
            assertTrue(shared.volumeCeilingMetersConfigured)
            val written = library.workouts.filter { it.folderId == REVISED_ID }
            assertEquals(
                proposed.workouts.map { Triple(it.date.toJavaLocalDate(), it.name, it.description) },
                written.map { Triple(revisedStart.plusDays(checkNotNull(it.day).toLong()), it.name, it.description) },
            )
            assertTrue(written.all { revisedStart.plusDays(checkNotNull(it.day).toLong()) > today }, "AC 225")
            assertEquals(oldWorkouts, library.workouts.filter { it.folderId == OLD_ID })
            assertEquals(NAME, library.folders.single { it.id == OLD_ID }.name)
            assertEquals(replacedRecord, store.load().plans.getValue("$OLD_ID"))
        }

    @Test
    fun `move AC 148 and 151 Realign carries an unchanged session's deviation to its new id, drops and lists a changed one's`() =
        runTest {
            val library = Library()
            layoff()
            storePrefs()
            storeAnchor()
            revisions()
            val proposed = checkNotNull(analyse().realignCard().proposal.plan).workouts
            val same = { w: WorkoutDto ->
                proposed.any { it.date.toJavaLocalDate() == oldDate(w.id) && it.name == w.name && it.description == w.description }
            }
            val ahead = oldWorkouts.filter { oldDate(it.id) >= firstDay() }
            val unchanged = ahead.first(same)
            val changed = ahead.first { !same(it) }
            val kept = deviationOf(unchanged.id, "Back-to-back hard days")
            val dropped = deviationOf(changed.id, "Limited day")
            storePrefs(replacedRecord.copy(acceptedDeviations = listOf(kept, dropped)))
            val context = analyse()

            assertIs<CreateResult.Success>(realigned(revisions(), context).second)

            val notes = context.realignCard().proposal.notes
            assertTrue("Dropped accepted deviation: Limited day — Reason for ${changed.id}" in notes, "$notes")
            assertTrue(notes.none { "Back-to-back" in it }, "$notes")
            val newId =
                library.workouts
                    .single { it.folderId == REVISED_ID && revisedStart.plusDays(checkNotNull(it.day).toLong()) == oldDate(unchanged.id) }
                    .id
            assertEquals(
                listOf(kept.copy(workoutId = newId)),
                store
                    .load()
                    .plans
                    .getValue("$REVISED_ID")
                    .acceptedDeviations,
            )
        }

    @Test
    fun `RR-2 Realign drops a plan-wide rule 5 deviation named for another taper, though its anchor session is unchanged`() =
        runTest {
            val library = Library()
            layoff()
            storePrefs()
            storeAnchor()
            revisions()
            val proposed = checkNotNull(analyse().realignCard().proposal.plan).workouts
            val unchanged =
                oldWorkouts.filter { oldDate(it.id) >= firstDay() }.first { w ->
                    proposed.any { it.date.toJavaLocalDate() == oldDate(w.id) && it.name == w.name && it.description == w.description }
                }
            val kept = deviationOf(unchanged.id, "Back-to-back hard days")
            val otherTaper = deviationOf(unchanged.id, "Volume peaks 9 weeks out, then falls every week")
            storePrefs(replacedRecord.copy(acceptedDeviations = listOf(kept, otherTaper)))

            assertIs<CreateResult.Success>(realigned(revisions(), analyse()).second)

            val newId =
                library.workouts
                    .single { it.folderId == REVISED_ID && revisedStart.plusDays(checkNotNull(it.day).toLong()) == oldDate(unchanged.id) }
                    .id
            assertEquals(
                listOf(kept.copy(workoutId = newId)),
                store
                    .load()
                    .plans
                    .getValue("$REVISED_ID")
                    .acceptedDeviations,
            )
        }

    @Test
    fun `AC 146 a taken realigned name gets the first free number, and a proposal failing its checks writes nothing`() =
        runTest {
            val library = Library()
            layoff()
            library.folders += FolderDto(TAKEN_ID, "$NAME (realigned ${formatShortDate(today)})", "PLAN", "${start}T00:00:00", OWNER)
            storePrefs()
            storeAnchor()
            val revisions = revisions()
            val context = analyse()
            val proposal = context.realignCard().proposal
            val failing = proposal.copy(failingChecks = listOf(CheckNames.LONG_RUN))

            assertEquals(
                CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, RevisionService.FAILS_CHECKS),
                revisions.acceptRealign(failing, checkNotNull(context.accept), OWNER, confirmedFor(OLD_ID)),
            )
            assertTrue(server.writes().isEmpty(), "${server.writes()}")

            assertIs<CreateResult.Success>(realigned(revisions, context).second)
            assertEquals("$NAME (realigned ${formatShortDate(today)}) 2", library.folders.single { it.id == REVISED_ID }.name)
        }

    @Test
    fun `AC 224, 148 the record is the proposed plan's own, with the replaced goal moved by the card`() =
        runTest {
            val library = Library()
            layoff()
            storePrefs()
            storeAnchor()
            val revisions = revisions()
            val context = analyse()
            val proposal = context.realignCard().proposal
            val proposed = checkNotNull(proposal.plan)
            val layoff = checkNotNull(proposal.layoff)
            assertIs<CreateResult.Success>(realigned(revisions, context).second)

            val record = store.load().plans.getValue("$REVISED_ID")
            assertEquals(PlanDetailsBlock.descriptionFor(record, null), library.folders.single { it.id == REVISED_ID }.description)
            val goal = assertNotNull(proposal.goal, "${proposal.notes}")
            assertEquals(
                DtoMapping.planRecord(proposed, REVISED_ID, OWNER, OWNER, revisedFrom = OLD_ID).copy(
                    goalTimeSec = goal.goalSec,
                    goalBeforeLayoff = DtoMapping.goalBeforeLayoffRecord(goal.from),
                ),
                record,
            )
            assertEquals(PlanOrigin.GENERATED, record.origin)
            assertEquals("$tomorrow", record.requestedStartDate)
            assertEquals(OLD_ID, record.revisedFrom)
            // Through the Accept day, which the realigned plan leaves unplanned (COR-9).
            assertEquals(DtoMapping.dateRangeRecord(DateStretch(layoff.first, today.toKotlinLocalDate())), record.realignedLayoff)
            assertEquals(replacedRecord.raceDate, record.raceDate)
            assertEquals(GoalBeforeLayoffRecord("${layoff.first}", GOAL_50_00, "${layoff.last}"), record.goalBeforeLayoff)
            assertEquals(
                DtoMapping.progressionBasisRecord(checkNotNull(checkNotNull(context.accept).athleteBasis)),
                record.basis,
                "the basis as of today",
            )
            // The stretches it was generated around: the layoff and the trip ahead.
            val stretches = record.stretches.map { DtoMapping.stretch(it) }
            assertTrue(stretches.any { it.first <= layoff.first && it.last >= layoff.last }, "$stretches")
            assertTrue(DateStretch(awayFirst, awayLast) in stretches, "$stretches")
        }

    @Test
    fun `AC 222 analysing the realigned plan right after gives no Away, Realign, rule 0 run, or rule 1, 2 or 5 card`() =
        runTest {
            Library()
            layoff()
            storePrefs()
            storeAnchor()
            val revisions = revisions()
            val before = analyse()
            assertTrue(before.suggestions.any { it.ruleId == RuleIds.rule(0) && it.targetWorkoutId != null }, "the fixture has a layoff")
            assertIs<CreateResult.Success>(realigned(revisions, before).second)

            val after = analyse()

            assertEquals(REVISED_ID, after.folderId)
            val unwanted =
                after.suggestions.filter {
                    it.ruleId in volumeRules + RuleIds.AWAY + RuleIds.REALIGN ||
                        (it.ruleId == RuleIds.rule(0) && it.targetWorkoutId != null)
                }
            assertEquals(emptyList(), unwanted.map { "${it.ruleId}: ${it.reason}" })
        }

    /** Today on Wednesday of week 7, after 29 days missed from Monday of week 3 through Monday of week 7, a trip ahead. */
    private fun longLayoff() {
        today = start.plusWeeks(7).plusDays(2)
        missed = DateStretch(start.plusWeeks(3), start.plusWeeks(7))
        awayFirst = start.plusWeeks(11).plusDays(1)
        awayLast = awayFirst.plusDays(2)
    }

    @Test
    fun `AC 145, 222 after more than 28 days off Shift later is gated as the analysis of its record judges it, and Rebuild is written`() =
        runTest {
            useBasePlan()
            Library()
            longLayoff()
            storePrefs()
            storeAnchor()
            val revisions = revisions()
            val before = analyse()
            val ctx = checkNotNull(before.accept)
            assertNull(checkNotNull(ctx.athleteBasis).currentVolume, "the layoff fills every week current volume counts")
            val input = checkNotNull(before.realignableInput)
            val shift = Realigner.propose(input, option = RealignOption.SHIFT_LATER)
            assertEquals(RealignOption.SHIFT_LATER, shift.option)
            // Judged by the basis its record stores, the graded return's first third of the pre-break weeks (COR-1, COR-4).
            assertNotNull(shift.basis.currentVolume)
            val record = RevisionService.shiftedRecord(replacedRecord, shift, REVISED_ID, OWNER, OWNER)
            val written =
                input.copy(
                    plan = checkNotNull(shift.shifted),
                    planIntent = DtoMapping.planIntent(record),
                    planBasis = record.basis?.let(DtoMapping::progressionBasis),
                )
            val rule1 = RulesEngine.analyse(written).filter { it.ruleId == RuleIds.rule(1) }
            assertEquals(rule1.isNotEmpty(), checkNotNull(Rule.R1.checkName) in shift.failingChecks, "${rule1.map { it.reason }}")
            assertEquals(shift.failingChecks.isEmpty(), shift.acceptable)
            if (!shift.acceptable) {
                assertEquals(
                    CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, RevisionService.FAILS_CHECKS),
                    revisions.acceptRealign(shift, ctx, OWNER, confirmedFor(OLD_ID)),
                )
                assertTrue(server.writes().isEmpty(), "${server.writes()}")
            }

            // Rebuilt from this week instead, from the same basis, it is written, and the next analysis cuts nothing.
            val rebuild = Realigner.propose(input, option = RealignOption.REBUILD)
            assertTrue(rebuild.acceptable, "${rebuild.failingChecks}")
            assertIs<CreateResult.Success>(realigned(revisions, before, rebuild).second)
            val after = analyse()

            assertEquals(REVISED_ID, after.folderId)
            assertEquals(emptyList(), after.suggestions.filter { it.ruleId in volumeRules }.map { it.reason })
        }

    @Test
    fun `AC 235 the morning after a Realign Accept, rested on the Accept day, no rule 0 run card, goal move or Realign card returns`() =
        runTest {
            Library()
            layoff()
            storePrefs()
            storeAnchor()
            val revisions = revisions()
            val before = analyse()
            assertIs<CreateResult.Success>(realigned(revisions, before).second)
            val accepted = today

            // The realigned plan starts tomorrow; the athlete rests on the Accept day, as it plans.
            rested = setOf(accepted)
            today = accepted.plusDays(1)
            val after = analyse()

            assertEquals(REVISED_ID, after.folderId)
            val rule0 = after.suggestions.filter { it.ruleId == RuleIds.rule(0) }
            assertEquals(emptyList(), rule0.filter { it.targetWorkoutId != null }.map { it.reason })
            assertTrue(rule0.none { it.action is SuggestionAction.StoreGoal }, "${rule0.map { it.reason }}")
            assertTrue(after.suggestions.none { it.ruleId == RuleIds.REALIGN }, "${after.suggestions.map { it.reason }}")
        }

    @Test
    fun `AC 148 a Realign Accept with no goal move keeps the replaced record's goal and goal before a layoff`() =
        runTest {
            Library()
            // No layoff and no time away: nothing moves the goal.
            val goalBefore = GoalBeforeLayoffRecord("${start.minusWeeks(4)}", GOAL_50_00 - 30, "${start.minusWeeks(3)}")
            storePrefs(replacedRecord.copy(goalBeforeLayoff = goalBefore), periods = emptyList())
            storeAnchor()
            val revisions = revisions()
            val context = analyse()
            val proposal = Realigner.propose(checkNotNull(context.realignableInput))
            assertNull(proposal.goal)

            assertIs<CreateResult.Success>(realigned(revisions, context, proposal).second)

            val record = store.load().plans.getValue("$REVISED_ID")
            assertEquals(GOAL_50_00, record.goalTimeSec)
            assertEquals(goalBefore, record.goalBeforeLayoff)
        }

    @Test
    fun `AC 133 a folder that is not applied, or another athlete's, gets no Realign card, and its Realign Accept writes nothing`() =
        runTest {
            val library = Library()
            layoff()
            library.folders += FolderDto(SPARE_ID, "Other plan", "PLAN", "${start}T00:00:00", OWNER)
            storePrefs()
            storeAnchor()
            val revisions = revisions()
            val applied = analyse()
            val proposal = known(applied.realignCard().proposal)

            library.applied = SPARE_ID
            val notApplied = AnalysisService(session).analyse(OLD_ID, null)
            assertTrue(notApplied.suggestions.none { it.ruleId == RuleIds.REALIGN })
            assertNull(notApplied.realignableInput)
            val refused = CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, PlanWriter.NOT_APPLIED)
            assertEquals(refused, revisions.acceptRealign(proposal, checkNotNull(notApplied.accept), OWNER))
            assertEquals(refused, revisions.acceptRealign(proposal, checkNotNull(notApplied.accept), OWNER, confirmedFor(SPARE_ID)))

            library.applied = OLD_ID
            for (record in listOf(replacedRecord.copy(athleteId = "i900072"), replacedRecord.copy(ownerId = "i900072"))) {
                storePrefs(record)
                val other = analyse()
                assertTrue(other.suggestions.none { it.ruleId == RuleIds.REALIGN })
                assertNull(other.realignableInput)
                assertEquals(
                    CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, RevisionService.OTHER_ATHLETE),
                    revisions.acceptRealign(proposal, checkNotNull(other.accept), OWNER, confirmedFor(OLD_ID)),
                )
            }
            assertTrue(server.writes().isEmpty(), "${server.writes()}")
        }

    /** The Realign card's holder on the Plan screen and in Suggestions (SPEC AC 77, 139, 226, 227). */
    @Nested
    inner class RealignHolderTest {
        private fun TestScope.realignHolder(
            athletes: List<String> = listOf(OWNER),
            onChanged: () -> Unit = {},
            onApplied: (String, Long?) -> Unit = { _, _ -> },
        ): RealignHolder {
            session = AthleteSession(testClient(server), OWNER, athletes, services())
            val writer = PlanWriter(session, VerificationRunner(session))
            val dispatcher = StandardTestDispatcher(testScheduler)
            return RealignHolder(
                session,
                AnalysisService(session),
                RevisionService(session, writer),
                backgroundScope,
                dispatcher,
                onChanged,
                onApplied,
            )
        }

        @Test
        fun `COR-1 a realigned plan written in the replaced plan's place is the one the suggestions analyse next`() =
            runTest {
                Library()
                layoff()
                storePrefs()
                storeAnchor()
                val told = mutableListOf<String>()
                val holder = realignHolder(onChanged = { told += "analyse" }, onApplied = { a, f -> told += "$a applied $f" })
                holder.open().join()
                testScheduler.advanceUntilIdle()
                known(assertNotNull(holder.state.value.proposal))

                holder.accept().join()

                assertTrue(assertIs<CreateResult.Success>(holder.state.value.result).applied)
                assertEquals(listOf("$OWNER applied $REVISED_ID", "analyse"), told, "the new plan chosen before the analysis runs")
            }

        @ParameterizedTest
        @EnumSource(value = PlanType::class, names = ["RACE", "BASE", "MAINTENANCE"])
        fun `AC 226 the Realign action is enabled and opens the card for a Race, Base or Maintenance plan built here`(type: PlanType) =
            runTest {
                Library()
                storePrefs(replacedRecord.copy(planType = type.name))
                storeAnchor()
                val holder = realignHolder()

                holder.refresh().join()
                assertTrue(holder.state.value.enabled, "${holder.state.value}")
                holder.open().join()
                testScheduler.advanceUntilIdle()

                val state = holder.state.value
                assertTrue(state.open, "$state")
                val proposal = assertNotNull(state.proposal, "${state.error}")
                assertEquals(type.hasRace, proposal.raceDate != null)
                assertTrue(proposal.diff.isNotEmpty())
                assertTrue(server.writes().isEmpty())
            }

        @Test
        fun `AC 227 the action is disabled, with its tooltip, with no applied plan, a Post-race plan or one not built here`() =
            runTest {
                assertEquals("Realign works on Race, Base building and Maintenance plans built here.", RealignHolder.DISABLED_TOOLTIP)
                val library = Library()
                val holder = realignHolder()
                val enabled =
                    suspend {
                        holder.refresh().join()
                        holder.state.value.enabled
                    }
                storePrefs(replacedRecord.copy(planType = PlanType.POST_RACE.name))
                storeAnchor()
                assertFalse(enabled())
                storePrefs(replacedRecord.copy(origin = PlanOrigin.EXTERNAL))
                storeAnchor()
                assertFalse(enabled())
                storePrefs()
                storeAnchor()
                assertTrue(enabled())
                library.applied = null
                assertFalse(enabled())
            }

        @Test
        fun `too-hard COR-2 a too-hard card's moved race date is proposed again as the too-hard card's`() =
            runTest {
                Library()
                layoff()
                storePrefs()
                storeAnchor()
                val holder = realignHolder()
                val analysed = analyse()
                val input = assertNotNull(analysed.realignableInput)
                val card = analysed.suggestions.first { it.ruleId == RuleIds.REALIGN }
                val tooHard = card.copy(action = SuggestionAction.Realign(Realigner.propose(input, tooHard = true)))
                holder.show(analysed, tooHard).join()
                testScheduler.advanceUntilIdle()
                val race = checkNotNull(plan.spec.raceDate?.toJavaLocalDate()).plusWeeks(2)

                holder.setRaceDate(race.toKotlinLocalDate()).join()
                testScheduler.advanceUntilIdle()

                assertEquals(Realigner.propose(input, race.toKotlinLocalDate(), tooHard = true), holder.state.value.proposal)
                assertTrue(server.writes().isEmpty())
            }

        @Test
        fun `AC 139 a moved race date regenerates the card, and Apply stores it in place of what the card showed it replaces`() =
            runTest {
                Library()
                layoff()
                storePrefs()
                storeAnchor()
                val holder = realignHolder()
                holder.open().join()
                testScheduler.advanceUntilIdle()
                val race = checkNotNull(plan.spec.raceDate?.toJavaLocalDate()).plusWeeks(2)

                holder.setRaceDate(race.toKotlinLocalDate()).join()
                testScheduler.advanceUntilIdle()

                val proposal = assertNotNull(holder.state.value.proposal)
                assertEquals(race.toKotlinLocalDate(), proposal.raceDate)
                assertEquals(
                    race,
                    proposal.plan
                        ?.spec
                        ?.raceDate
                        ?.toJavaLocalDate(),
                )
                // The chart is the proposal's: its weeks hold exactly the realigned plan's workouts, and its race the new date.
                val chart = assertNotNull(holder.state.value.chart)
                assertEquals(race.toKotlinLocalDate(), chart.raceDate)
                assertEquals(proposal.plan?.workouts?.size, chart.weeks.sumOf { it.proposed.size })
                known(proposal)
                val shown =
                    assertNotNull(
                        holder.state.value.replace
                            ?.prompt,
                    ).info
                assertEquals(NAME, shown.currentPlanName)
                assertTrue(server.writes().isEmpty())
                holder.accept().join()

                assertIs<CreateResult.Success>(holder.state.value.result)
                assertEquals(shown, holder.state.value.replaced)
                assertEquals(
                    "$race",
                    store
                        .load()
                        .plans
                        .getValue("$REVISED_ID")
                        .raceDate,
                )
                assertEquals(replacedRecord, store.load().plans.getValue("$OLD_ID"))
            }

        @Test
        fun `AC 77 an Away card running into the taper carries the later-race note, and show without a card proposes with the race date`() =
            runTest {
                Library()
                storePrefs()
                storeAnchor()
                val suggestions = holder()
                suggestions.analyse().join()
                val context = assertNotNull(suggestions.state.value.context)
                val away = context.away().revise
                val note = assertNotNull(away.laterRace, "the 14-day trip's window runs into the peak week")
                assertTrue(away.realignOffered)
                assertTrue(note.message() in awayCardNotes(context.away()), "${awayCardNotes(context.away())}")
                val realign =
                    RealignHolder(
                        session,
                        AnalysisService(session),
                        RevisionService(session, PlanWriter(session, VerificationRunner(session))),
                        backgroundScope,
                        StandardTestDispatcher(testScheduler),
                    )

                realign.show(context, null).join()
                testScheduler.advanceUntilIdle()

                val proposal = assertNotNull(realign.state.value.proposal)
                assertTrue(realign.state.value.open)
                assertEquals(plan.spec.raceDate, proposal.raceDate, "the race date, editable on the card")
            }

        @Test
        fun `AC 227 the action is disabled with no record for the applied plan or a record for another athlete or owner`() =
            runTest {
                Library()
                val holder = realignHolder()
                val enabled =
                    suspend {
                        holder.refresh().join()
                        holder.state.value.enabled
                    }
                store.update { it.copy(plans = emptyMap()) }
                assertFalse(enabled())
                // A record from before run days were recorded is not realigned anywhere, so no action does nothing (COR-6).
                storePrefs(replacedRecord.copy(runDays = null))
                assertFalse(enabled())
                assertNull(analyse().realignableInput)
                for (record in listOf(replacedRecord.copy(athleteId = "i900072"), replacedRecord.copy(ownerId = "i900072"))) {
                    storePrefs(record)
                    assertFalse(enabled(), "$record")
                }
                storePrefs()
                assertTrue(enabled())

                // Opened on a plan that can no longer be realigned, the card closes with the tooltip's reason.
                storePrefs(replacedRecord.copy(origin = PlanOrigin.EXTERNAL))
                holder.open().join()
                testScheduler.advanceUntilIdle()
                assertFalse(holder.state.value.open)
                assertFalse(holder.state.value.enabled)
                assertEquals(RealignHolder.DISABLED_TOOLTIP, holder.state.value.error)
            }

        @Test
        fun `AC 141 a Base plan's card opens on Rebuild from this week and switches to Shift later and back`() =
            runTest {
                useBasePlan()
                Library()
                layoff()
                storePrefs()
                storeAnchor()
                val holder = realignHolder()
                holder.open().join()
                testScheduler.advanceUntilIdle()
                val rebuild = assertNotNull(holder.state.value.proposal)
                assertEquals(RealignOption.REBUILD, rebuild.option)
                assertNotNull(rebuild.plan)
                assertNull(rebuild.shifted)

                holder.setOption(RealignOption.SHIFT_LATER).join()
                testScheduler.advanceUntilIdle()
                val shift = assertNotNull(holder.state.value.proposal)
                assertEquals(RealignOption.SHIFT_LATER, shift.option)
                assertNotNull(shift.shifted)

                holder.setOption(RealignOption.REBUILD).join()
                testScheduler.advanceUntilIdle()
                assertEquals(rebuild, holder.state.value.proposal)
            }

        @Test
        fun `AC 140 a race moved too close leaves no preview, and moved again to 10 weeks out the card previews and can be accepted`() =
            runTest {
                Library()
                storePrefs()
                storeAnchor()
                val holder = realignHolder()
                holder.open().join()
                testScheduler.advanceUntilIdle()
                val week = mondayOnOrBefore(tomorrow)
                val saturday = { weeks: Long -> week.plusWeeks(weeks).with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY)) }

                holder.setRaceDate(saturday(4).toKotlinLocalDate()).join()
                testScheduler.advanceUntilIdle()
                val close = assertNotNull(holder.state.value.proposal)
                assertEquals(listOf(Realigner.TOO_CLOSE), close.notes)
                assertNull(close.plan)
                assertFalse(close.acceptable)
                assertFalse(holder.raceDateSelectable(saturday(4).toKotlinLocalDate()), "the field offers no date too close")
                assertTrue(holder.raceDateSelectable(saturday(9).toKotlinLocalDate()))

                holder.setRaceDate(saturday(9).toKotlinLocalDate()).join()
                testScheduler.advanceUntilIdle()
                val later = assertNotNull(holder.state.value.proposal)
                assertEquals(
                    saturday(9),
                    later.plan
                        ?.spec
                        ?.raceDate
                        ?.toJavaLocalDate(),
                )
                assertTrue(later.acceptable, "${later.failingChecks}")
            }

        @Test
        fun `AC 225 a proposal accepted after midnight writes nothing and is proposed again for the new day, which Accept then writes`() =
            runTest {
                Library()
                layoff()
                // Not yet run today, so the proposal starts today (REQUEST 14).
                rested = setOf(today)
                storePrefs()
                storeAnchor()
                val holder = realignHolder()
                holder.open().join()
                testScheduler.advanceUntilIdle()
                val yesterdays = known(assertNotNull(holder.state.value.proposal))
                assertEquals(
                    today,
                    yesterdays.plan
                        ?.spec
                        ?.startDate
                        ?.toJavaLocalDate(),
                )

                today = today.plusDays(1)
                holder.accept().join()
                testScheduler.advanceUntilIdle()

                assertEquals(
                    CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, RevisionService.NEW_DAY, newDay = true),
                    holder.state.value.result,
                )
                assertTrue(server.writes().isEmpty(), "${server.writes()}")
                val todays = known(assertNotNull(holder.state.value.proposal, "proposed again"))
                assertEquals(
                    firstDay(),
                    todays.plan
                        ?.spec
                        ?.startDate
                        ?.toJavaLocalDate(),
                )
                assertEquals(yesterdays.raceDate, todays.raceDate)

                val shown =
                    assertNotNull(
                        holder.state.value.replace
                            ?.prompt,
                        "read again for the new day",
                    ).info
                holder.accept().join()
                testScheduler.runCurrent()
                assertIs<CreateResult.Success>(holder.state.value.result)
                assertEquals(shown, holder.state.value.replaced)
                val written = server.writes().filter { it.path.endsWith("/workouts") }
                assertEquals(todays.plan?.workouts?.size, written.size)
                assertTrue(checkNotNull(todays.plan).workouts.all { it.date >= firstDay().toKotlinLocalDate() })
            }

        @Test
        fun `AC 146 a calendar changed since the card was shown writes nothing, updates the card with a note, and Apply again writes`() =
            runTest {
                val library = Library()
                layoff()
                storePrefs()
                storeAnchor()
                val holder = realignHolder()
                holder.open().join()
                testScheduler.advanceUntilIdle()
                known(assertNotNull(holder.state.value.proposal))
                val shown =
                    assertNotNull(
                        holder.state.value.replace
                            ?.prompt,
                    )
                library.deletedEvents += shown.token.eventIds.first()

                holder.accept().join()
                testScheduler.runCurrent()

                assertTrue(server.writes().isEmpty(), "${server.writes()}")
                assertNull(holder.state.value.result)
                val updated = assertNotNull(holder.state.value.replace)
                assertTrue(updated.changed)
                val fresh = assertNotNull(updated.prompt)
                assertEquals(shown.info.futureWorkoutEventCount - 1, fresh.info.futureWorkoutEventCount)
                assertNotNull(holder.state.value.proposal, "the card stays, updated")

                holder.accept().join()
                testScheduler.runCurrent()

                assertIs<CreateResult.Success>(holder.state.value.result)
                assertEquals(fresh.info, holder.state.value.replaced)
            }

        @Test
        fun `AC 146 a calendar that couldn't be read leaves Apply off, and it writes nothing`() =
            runTest {
                val library = Library()
                layoff()
                storePrefs()
                storeAnchor()
                library.failReplaceRead = true
                val holder = realignHolder()
                holder.open().join()
                testScheduler.advanceUntilIdle()
                known(assertNotNull(holder.state.value.proposal))
                assertNull(assertNotNull(holder.state.value.replace).prompt, "fails closed")

                holder.accept().join()
                testScheduler.runCurrent()

                assertNull(holder.state.value.result)
                assertTrue(server.writes().isEmpty(), "${server.writes()}")
            }

        @Test
        fun `G RR-1 midnight between the stale-day check and the writer's read of today writes nothing and proposes again`() =
            runTest {
                val library = Library()
                layoff()
                // Not yet run today, so the proposal starts today and the writer's new today is past its first day (REQUEST 14).
                rested = setOf(today)
                storePrefs()
                storeAnchor()
                val holder = realignHolder()
                holder.open().join()
                testScheduler.advanceUntilIdle()
                known(assertNotNull(holder.state.value.proposal))
                // The day turns once RevisionService has judged the proposal current, as the writer reads today under its lock.
                library.onTrainingPlanRead = {
                    if (OWNER in session.writes.inFlight.value) {
                        today = today.plusDays(1)
                        library.onTrainingPlanRead = {}
                    }
                }

                holder.accept().join()
                testScheduler.advanceUntilIdle()

                assertEquals(
                    CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, RevisionService.NEW_DAY, newDay = true),
                    holder.state.value.result,
                )
                assertTrue(server.writes().isEmpty(), "${server.writes()}")
                val todays = known(assertNotNull(holder.state.value.proposal, "proposed again"))
                assertEquals(
                    firstDay(),
                    todays.plan
                        ?.spec
                        ?.startDate
                        ?.toJavaLocalDate(),
                )
            }

        @Test
        fun `H RR-1 midnight during the POSTs leaves the realigned folder unapplied and proposes again for the new day`() =
            runTest {
                val library = Library()
                layoff()
                // Not yet run today, so the proposal starts today (REQUEST 14).
                rested = setOf(today)
                storePrefs()
                storeAnchor()
                val holder = realignHolder()
                holder.open().join()
                testScheduler.advanceUntilIdle()
                known(assertNotNull(holder.state.value.proposal))
                // The day turns after the checks before the first write, while the workouts are posted.
                library.onWorkoutPost = {
                    today = today.plusDays(1)
                    library.onWorkoutPost = {}
                }

                holder.accept().join()
                testScheduler.advanceUntilIdle()

                val refused = assertIs<CreateResult.Failure>(holder.state.value.result)
                assertTrue(refused.message.startsWith("${RevisionService.NEW_DAY}. Created folder $REVISED_ID"), refused.message)
                assertTrue(refused.newDay)
                assertTrue(refused.message.endsWith(PlanWriter.UNAPPLIED_NOTICE), refused.message)
                assertTrue(server.writes().none { it.method == "PUT" || it.method == "DELETE" }, "${server.writes()}")
                assertEquals(OLD_ID, library.applied)
                val todays = known(assertNotNull(holder.state.value.proposal, "proposed again"))
                assertEquals(
                    firstDay(),
                    todays.plan
                        ?.spec
                        ?.startDate
                        ?.toJavaLocalDate(),
                )
            }

        @Test
        fun `a closed automatic card stays closed when analysed again, Close clears a write's result, and an open card keeps its edits`() =
            runTest {
                Library()
                layoff()
                storePrefs()
                storeAnchor()
                val holder = realignHolder()
                val context = analyse()
                val card = context.realignCard()
                holder.show(context, card).join()
                testScheduler.advanceUntilIdle()

                // Analysed again while open: the edited race date and what Apply replaces stay.
                val race = checkNotNull(plan.spec.raceDate?.toJavaLocalDate()).plusWeeks(2)
                holder.setRaceDate(race.toKotlinLocalDate()).join()
                testScheduler.advanceUntilIdle()
                known(checkNotNull(holder.state.value.proposal))
                val read = assertNotNull(holder.state.value.replace)
                val again = analyse()
                holder.show(again, again.realignCard()).join()
                testScheduler.advanceUntilIdle()
                assertEquals(
                    race.toKotlinLocalDate(),
                    holder.state.value.proposal
                        ?.raceDate,
                )
                assertEquals(read, holder.state.value.replace)
                holder.accept().join()
                testScheduler.runCurrent()
                assertIs<CreateResult.Success>(holder.state.value.result)
                assertEquals(
                    "$race",
                    store
                        .load()
                        .plans
                        .getValue("$REVISED_ID")
                        .raceDate,
                )

                // Close after the write clears its result; the card for this layoff stays closed when analysed again.
                holder.close()
                assertEquals(null to false, holder.state.value.result to holder.state.value.open)
                holder.show(context, card).join()
                testScheduler.advanceUntilIdle()
                assertFalse(holder.state.value.open)
                assertNull(holder.state.value.proposal)
                // On request it still opens.
                holder.show(context, null).join()
                testScheduler.advanceUntilIdle()
                assertTrue(holder.state.value.open)
            }

        @Test
        fun `a card applied after an athlete switch writes nothing, the switch voiding what it read`() =
            runTest {
                Library()
                layoff()
                storePrefs()
                storeAnchor()
                val holder = realignHolder(listOf(OWNER, COACHED))
                val context = analyse()
                holder.show(context, context.realignCard()).join()
                testScheduler.advanceUntilIdle()
                known(checkNotNull(holder.state.value.proposal))
                assertEquals(
                    OWNER,
                    holder.state.value.replace
                        ?.athleteId,
                )

                session.select(COACHED)
                // Applied before the holder hears of the switch: the read was made for the athlete selected before.
                holder.accept().join()
                testScheduler.runCurrent()
                assertNull(holder.state.value.replace)
                assertTrue(server.writes().isEmpty(), "${server.writes()}")

                session.select(OWNER)
                testScheduler.runCurrent()
                holder.show(context, context.realignCard()).join()
                testScheduler.advanceUntilIdle()
                session.select(COACHED)
                testScheduler.runCurrent()
                holder.accept().join()
                testScheduler.runCurrent()
                assertTrue(server.writes().isEmpty(), "${server.writes()}")
            }

        @Test
        fun `rejecting the automatic card stores its fingerprint, so the next analysis omits it, and an athlete switch closes the card`() =
            runTest {
                Library()
                layoff()
                storePrefs()
                storeAnchor()
                val holder = realignHolder(listOf(OWNER, COACHED))
                val context = analyse()
                val card = context.realignCard()
                holder.show(context, card).join()
                testScheduler.advanceUntilIdle()
                assertEquals(card.proposal, holder.state.value.proposal)

                holder.reject().join()

                assertFalse(holder.state.value.open)
                assertTrue(card.fingerprint in store.load().settings(OWNER).rejectedFingerprints)
                // The card shown was the too-hard one, which the layoff's own card follows once it is rejected (too-hard COR-4).
                val next = analyse().suggestions.filter { it.ruleId == RuleIds.REALIGN }
                assertTrue(next.none { it.fingerprint == card.fingerprint }, "${next.map { it.reason }}")
                assertEquals(listOf(Realigner.fingerprint(checkNotNull(card.proposal.layoff))), next.map { it.fingerprint })

                holder.open().join()
                testScheduler.advanceUntilIdle()
                assertNotNull(holder.state.value.proposal, "on request it still shows")
                session.select(COACHED)
                testScheduler.runCurrent()
                assertEquals(RealignState(writing = false), holder.state.value.copy(enabled = false, error = null))
            }
    }

    private fun TestScope.holder(athletes: List<String> = listOf(OWNER)): SuggestionsHolder {
        session = AthleteSession(testClient(server), OWNER, athletes, services())
        val writer = PlanWriter(session, VerificationRunner(session))
        return SuggestionsHolder(
            DesktopSuggestionsSession(
                session,
                AnalysisService(session),
                AcceptService(session, VerificationRunner(session)),
                ThresholdWriter(session),
                testPlanDetailsWriter(session),
                RevisionService(session, writer),
            ),
            backgroundScope,
            DesktopAcceptPolicy,
            com.runningcoach.ui.AlwaysReadyPlanHistoryGate,
        )
    }

    private companion object {
        const val OWNER = "i900071"
        const val NAME = "Spring 10K"
        const val OLD_ID = 610L
        const val REVISED_ID = 620L
        const val TAKEN_ID = 700L
        const val SPARE_ID = 630L
        const val COACHED = "i900073"
        const val OLD_WORKOUT_BASE = 6100L
        const val REVISED_WORKOUT_BASE = 6200L
        const val EVENT_BASE = 90000L
        const val HISTORY_WEEKS = 6L
        const val BASE_WEEKS = 12
        const val LIMITED_MINUTES = 40

        // A ceiling over the athlete's volume, so the plan's weeks rise with its levels.
        const val RISING_CEILING = 1.4
        const val PEAK_WEEK = 8
        const val FIRST_TAPER_WEEK = 9
        const val WEDNESDAY_OF_WEEK_6 = 37
        const val EASY_PACE_SEC = 540.0
        const val SECONDS_PER_MINUTE = 60
        const val DATE_LENGTH = 10

        // 50:00 moved 2% for a 14-day stretch.
        const val GOAL_50_00 = 3000
        const val GOAL_51_00 = 3060

        const val FIVE_K_SEC = 1500.0

        val SINGLE_STEP = Regex("""- (\S+) ([\d.]+)mi (\d+:\d+)/mi-(\d+:\d+)/mi Pace intensity=active""")
    }
}
