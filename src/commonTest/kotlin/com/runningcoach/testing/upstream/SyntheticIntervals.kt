package com.runningcoach.testing.upstream

import com.runningcoach.data.ActivityDto
import com.runningcoach.data.AthleteTrainingAvailabilityDto
import com.runningcoach.data.EventDto
import com.runningcoach.data.FolderDto
import com.runningcoach.data.IntervalDto
import com.runningcoach.data.SportSettingsDto
import com.runningcoach.data.WorkoutDto
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A deterministic synthetic intervals.icu account. Every id, name and key is invented; nothing is real user data.
 *
 * - [COACH] owns the workout library, holds [API_KEY] (Basic) and [OAUTH_TOKEN] (Bearer), and coaches [RUNNER] and
 *   [BLOCKING_RUNNER].
 * - [RUNNER] has activities, wellness, a holiday, and the plan [PLAN_FOLDER] applied from [PLAN_START].
 * - [BLOCKING_RUNNER] is coached but has not allowed coach apps: OAuth requests for them get 403, API-key ones succeed.
 * - [STRANGER] exists but is not coached: every request for them gets 403.
 */
object SyntheticIntervals {
    const val COACH = "i900001"
    const val RUNNER = "i900002"
    const val BLOCKING_RUNNER = "i900003"
    const val STRANGER = "i900004"

    const val API_KEY = "synthetic-api-key-not-real"
    const val OAUTH_TOKEN = "synthetic-oauth-token-not-real"

    val TODAY: LocalDate = LocalDate(2026, 12, 7)
    val PLAN_START: LocalDate = LocalDate(2026, 11, 30)
    const val PLAN_FOLDER = 3_001L
    const val OTHER_FOLDER = 3_002L
    const val RUN_SETTINGS = 501L
    const val HOLIDAY_EVENT = 4_001L
    const val NOTE_EVENT = 4_002L

    val apiKeyCredential = FakeCredential(API_KEY, COACH, setOf(RUNNER, BLOCKING_RUNNER))
    val oauthCredential = FakeCredential(OAUTH_TOKEN, COACH, setOf(RUNNER, BLOCKING_RUNNER), oauth = true)

    /** Plan workouts by day offset from [PLAN_START]: easy, intervals, long run, then a second week. */
    private val planWorkouts =
        listOf(
            Triple(0, "Easy 8 km", "- 8km Z2 Pace"),
            Triple(2, "5 x 1 km", "Warmup\n- 2km Z2 Pace\n\nMain Set 5x\n- 1km Z4 Pace\n- 2m Z1 Pace\n\nCooldown\n- 2km Z2 Pace"),
            Triple(6, "Long run 16 km", "- 16km Z2 Pace"),
            Triple(8, "Easy 8 km", "- 8km Z2 Pace"),
            Triple(13, "Long run 18 km", "- 18km Z2 Pace"),
        )

    fun state(): UpstreamState {
        var state =
            UpstreamState(nextId = 10_000)
                .withAthlete(FakeAthlete(COACH, "Synthetic Coach"))
                .withAthlete(
                    FakeAthlete(
                        RUNNER,
                        "Synthetic Runner",
                        timezone = "America/Chicago",
                        trainingAvailability = listOf(AthleteTrainingAvailabilityDto(dayOfWeek = 3, trainingAvailability = "UNAVAILABLE")),
                    ),
                ).withAthlete(FakeAthlete(BLOCKING_RUNNER, "Synthetic Private Runner", allowsCoachApps = false))
                .withAthlete(FakeAthlete(STRANGER, "Synthetic Stranger"))
                .withCredential(apiKeyCredential)
                .withCredential(oauthCredential)
        listOf(COACH, RUNNER, BLOCKING_RUNNER).forEachIndexed { i, athlete ->
            state =
                state.withSportSettings(
                    athlete,
                    SportSettingsDto(
                        id = RUN_SETTINGS + i,
                        types = listOf("Run", "VirtualRun", "TrailRun"),
                        thresholdPace = 4.0,
                        hrZones = listOf(130, 145, 160, 172, 185),
                        hrZoneNames = listOf("Z1", "Z2", "Z3", "Z4", "Z5"),
                    ),
                )
        }
        // Four weeks of runs before TODAY: easy days, a weekly long run and one 10K race.
        (1..28).filter { it % 7 !in setOf(3, 5) }.forEach { daysAgo ->
            val day = TODAY.minus(daysAgo, DateTimeUnit.DAY)
            val long = daysAgo % 7 == 1
            val race = daysAgo == 15
            val distance =
                if (race) {
                    10_000.0
                } else if (long) {
                    16_000.0
                } else {
                    8_000.0
                }
            state =
                state.withActivities(
                    RUNNER,
                    ActivityDto(
                        id = "a$daysAgo",
                        startDateLocal = "${day}T07:00:00",
                        type = "Run",
                        distance = distance,
                        movingTime = (distance / if (race) 4.2 else 3.2).toInt(),
                        elapsedTime = (distance / if (race) 4.2 else 3.1).toInt(),
                        race = race,
                        name = if (race) "Synthetic 10K" else "Synthetic run",
                        averageHeartrate = if (race) 176.0 else 142.0,
                    ),
                )
        }
        state = state.withIntervals("a15", listOf(IntervalDto("WORK", 2_380, 10_000.0)))
        (0..13).forEach { daysAgo ->
            val day = TODAY.minus(daysAgo, DateTimeUnit.DAY)
            state =
                state.withWellness(
                    RUNNER,
                    buildJsonObject {
                        put("id", day.toString())
                        put("ctl", 52.0 - daysAgo * 0.2)
                        put("atl", 55.0 - daysAgo * 0.1)
                        put("restingHR", 48)
                        put("hrv", 71.5)
                        put("comments", "synthetic")
                    },
                )
        }
        state =
            state
                .withFolder(COACH, FolderDto(PLAN_FOLDER, "Synthetic 10K plan", "PLAN", "${PLAN_START}T00:00:00", COACH))
                .withFolder(COACH, FolderDto(OTHER_FOLDER, "Synthetic library", "FOLDER", null, COACH))
        planWorkouts.forEachIndexed { i, (day, name, description) ->
            state = state.withWorkout(COACH, WorkoutDto(5_001L + i, PLAN_FOLDER, day, name, description, "Run"))
        }
        state = state.withWorkout(COACH, WorkoutDto(5_101L, OTHER_FOLDER, 0, "Library strides", "- 6x 20s Z5 Pace", "Run"))
        state = state.withAppliedPlan(RUNNER, AppliedPlan(PLAN_FOLDER, PLAN_START.toString()))
        state.workoutsOf(COACH, PLAN_FOLDER).forEachIndexed { i, workout ->
            state =
                state.withEvent(
                    RUNNER,
                    EventDto(
                        id = 6_001L + i,
                        category = "WORKOUT",
                        startDateLocal = "${PLAN_START.plus(workout.day ?: 0, DateTimeUnit.DAY)}T00:00:00",
                        name = workout.name,
                        planFolderId = PLAN_FOLDER,
                        planWorkoutId = workout.id,
                        description = workout.description,
                        type = "Run",
                    ),
                )
        }
        return state
            .withEvent(
                RUNNER,
                EventDto(
                    id = HOLIDAY_EVENT,
                    category = "HOLIDAY",
                    startDateLocal = "2026-12-24T00:00:00",
                    endDateLocal = "2026-12-27T00:00:00",
                    name = "Synthetic holiday",
                    trainingAvailability = "UNAVAILABLE",
                ),
            ).withEvent(RUNNER, EventDto(NOTE_EVENT, "NOTE", "2026-12-10T00:00:00", name = "Synthetic note"))
    }

    fun upstream(options: UpstreamOptions = UpstreamOptions()) = FakeIntervalsUpstream(state(), options)

    /** Plan workout events of [RUNNER] on or after [from], as the fake currently stores them. */
    fun plannedEvents(
        upstream: FakeIntervalsUpstream,
        from: LocalDate = TODAY,
    ): List<EventDto> =
        upstream.state.eventsOf(RUNNER).filter {
            it.planFolderId == PLAN_FOLDER && LocalDate.parse(it.startDateLocal.take(10)) >= from
        }
}

/** Builds a GET or write request as the desktop client sends it, for driving the fake without an HTTP adapter. */
fun upstreamRequest(
    method: String,
    route: String,
    credential: FakeCredential = SyntheticIntervals.apiKeyCredential,
    query: Map<String, String> = emptyMap(),
    body: String = "",
): UpstreamRequest =
    UpstreamRequest(
        method = method,
        path = if (route.startsWith("/api/")) route else API_PREFIX + route,
        query = query,
        headers =
            buildMap {
                put("Authorization", credential.authorization)
                put("Accept", "application/json")
                if (body.isNotEmpty()) put("Content-Type", "application/json")
            },
        body = body,
    )
