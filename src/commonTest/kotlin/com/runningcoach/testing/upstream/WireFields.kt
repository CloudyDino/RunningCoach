package com.runningcoach.testing.upstream

import com.runningcoach.data.IntervalsJson
import kotlinx.serialization.json.JsonObject

/**
 * intervals.icu wire field names, written out literally rather than taken from the production DTOs, so a misspelt
 * `@SerialName` shows up as an unknown field instead of round-tripping through the fake unnoticed. Unknown write fields
 * do not change the response (the real API ignores them too) but are recorded in [UpstreamExchange.unknownFields].
 */
object WireFields {
    val EVENT_WRITE =
        setOf(
            "category",
            "start_date_local",
            "end_date_local",
            "name",
            "description",
            "type",
            "training_availability",
            "max_training_time",
            "can_train_sports",
            "plan_folder_id",
            "plan_workout_id",
            "distance",
            "distance_target",
            "external_id",
        )
    val FOLDER_WRITE =
        setOf(
            "type",
            "name",
            "description",
            "start_date_local",
            "activity_types",
            "workout_targets",
            "starting_ctl",
            "starting_atl",
        )
    val FOLDER_DOCUMENT =
        setOf(
            "athlete_id",
            "id",
            "type",
            "name",
            "description",
            "children",
            "visibility",
            "start_date_local",
            "rollout_weeks",
            "auto_rollout_day",
            "read_only_workouts",
            "starting_ctl",
            "starting_atl",
            "activity_types",
            "num_workouts",
            "duration_weeks",
            "hours_per_week_min",
            "hours_per_week_max",
            "workout_targets",
            "blurb",
            "canEdit",
            "sharedWithCount",
            "shareToken",
            "owner",
        )
    val WORKOUT_WRITE = setOf("folder_id", "type", "day", "name", "description")
    val TRAINING_PLAN_WRITE = setOf("training_plan_id", "training_plan_start_date")
    val SPORT_SETTINGS_WRITE = setOf("threshold_pace", "types", "hr_zones", "hr_zone_names")
    val OAUTH_FORM = setOf("client_id", "code", "code_verifier")

    /** Response keys the fake may send, per resource, for pinning its output in tests. */
    val EVENT_RESPONSE = EVENT_WRITE + "id"
    val WORKOUT_RESPONSE = WORKOUT_WRITE + setOf("id", "workout_doc")
    val FOLDER_RESPONSE = setOf("id", "name", "type", "start_date_local", "athlete_id")
    val TRAINING_PLAN_RESPONSE = setOf("athlete_id", "training_plan_id", "training_plan_start_date", "timezone", "training_plan")
    val ACTIVITY_RESPONSE =
        setOf(
            "id",
            "start_date_local",
            "type",
            "distance",
            "moving_time",
            "elapsed_time",
            "race",
            "paired_event_id",
            "name",
            "average_heartrate",
        )
    val SPORT_SETTINGS_RESPONSE = setOf("id", "types", "threshold_pace", "hr_zones", "hr_zone_names")
    val ATHLETE_RESPONSE = setOf("id", "name", "sportSettings", "training_availability", "icu_api_key", "timezone")

    fun unknown(request: UpstreamRequest): List<String> {
        if (!request.isWrite) return emptyList()
        if (request.path == OAUTH_TOKEN_PATH) {
            return request.body
                .split("&")
                .filter { it.isNotEmpty() }
                .map { it.substringBefore("=") }
                .filter { it !in OAUTH_FORM }
        }
        val segments = request.route.removePrefix("/").split("/")
        val allowed =
            when {
                request.method == "DELETE" -> emptySet()
                segments.size < 3 || segments[0] != "athlete" -> return emptyList()
                segments[2] == "events" -> EVENT_WRITE
                segments[2] == "folders" && request.method == "PUT" -> FOLDER_DOCUMENT
                segments[2] == "folders" -> FOLDER_WRITE
                segments[2] == "workouts" -> WORKOUT_WRITE
                segments[2] == "training-plan" -> TRAINING_PLAN_WRITE
                segments[2] == "sport-settings" -> SPORT_SETTINGS_WRITE
                else -> return emptyList()
            }
        if (request.body.isEmpty()) return emptyList()
        val body =
            try {
                IntervalsJson.parseToJsonElement(request.body) as? JsonObject
            } catch (e: IllegalArgumentException) {
                null
            } ?: return listOf("<body is not a JSON object>")
        return body.keys.filter { it !in allowed }
    }
}
