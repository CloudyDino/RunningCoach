package com.runningcoach.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/** JSON configuration shared by every intervals.icu request and response body. */
val IntervalsJson =
    Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

/** Athlete profile from `GET /athlete/{id}`; the server's `icu_api_key` field is deliberately not modelled. */
@Serializable
data class AthleteDto(
    val id: String,
    val name: String? = null,
    val sportSettings: List<SportSettingsDto> = emptyList(),
    @SerialName("measurement_preference") val measurementPreference: String? = null,
    /** `GET /athlete/{id}`'s Fitness-page Form display preference. */
    @SerialName("icu_form_as_percent") val formAsPercent: Boolean? = null,
    /**
     * The athlete's standing availability per weekday; a weekday not listed is NORMAL. Nullable, as the API may send
     * null, which must not fail the whole profile. Read only, never sent.
     */
    @SerialName("training_availability") val trainingAvailability: List<AthleteTrainingAvailabilityDto>? = null,
    val timezone: String? = null,
)

/** One weekday of the OpenAPI `AthleteTrainingAvailability` schema. */
@Serializable
data class AthleteTrainingAvailabilityDto(
    @SerialName("day_of_week") val dayOfWeek: Int? = null,
    /** NORMAL, LIMITED or UNAVAILABLE. */
    @SerialName("training_availability") val trainingAvailability: String? = null,
    /** Seconds. */
    @SerialName("max_training_time") val maxTrainingTime: Int? = null,
    @SerialName("can_train_sports") val canTrainSports: List<String>? = null,
)

/** Per-sport settings of an athlete: one record, by numeric [id], shared by every activity type in [types]. */
@Serializable
data class SportSettingsDto(
    val id: Long? = null,
    val types: List<String> = emptyList(),
    /** Threshold pace in metres per second. */
    @SerialName("threshold_pace") val thresholdPace: Double? = null,
    /** Each heart-rate zone's top in bpm, lowest zone first. */
    @SerialName("hr_zones") val hrZones: List<Int>? = null,
    /** Each heart-rate zone's name, in [hrZones]' order. */
    @SerialName("hr_zone_names") val hrZoneNames: List<String>? = null,
)

/** Body of `PUT /athlete/{id}/sport-settings/{settingsId}`: only the fields sent are changed. */
@Serializable
data class SportSettingsUpdateDto(
    /** Metres per second, whatever pace unit the athlete displays. */
    @SerialName("threshold_pace") val thresholdPace: Double,
)

/** Activity summary from `GET /athlete/{id}/activities`. */
@Serializable
data class ActivityDto(
    val id: String,
    @SerialName("start_date_local") val startDateLocal: String,
    val type: String? = null,
    val distance: Double? = null,
    @SerialName("moving_time") val movingTime: Int? = null,
    @SerialName("elapsed_time") val elapsedTime: Int? = null,
    val race: Boolean? = null,
    @SerialName("paired_event_id") val pairedEventId: Long? = null,
    val name: String? = null,
    @SerialName("average_heartrate") val averageHeartrate: Double? = null,
    @SerialName("icu_training_load") val icuTrainingLoad: Double? = null,
)

/** Activity with its recorded intervals, from `GET /athlete/{id}/activities/{ids}?intervals=true`. */
@Serializable
data class ActivityDetailDto(
    val id: String,
    @SerialName("icu_intervals") val icuIntervals: List<IntervalDto>? = null,
)

/** One recorded interval of an activity. */
@Serializable
data class IntervalDto(
    val type: String? = null,
    @SerialName("elapsed_time") val elapsedTime: Int? = null,
    val distance: Double? = null,
)

/** One day of wellness data: every numeric field of the record keyed by its JSON name. */
data class WellnessDto(
    val date: String,
    val values: Map<String, Double>,
) {
    companion object {
        /** Builds a record from a wellness JSON object whose `id` is the date; non-numeric fields are dropped. */
        fun fromJson(json: JsonObject): WellnessDto {
            val date = (json.getValue("id") as JsonPrimitive).content
            val values =
                json
                    .filterKeys { it != "id" }
                    .mapNotNull { (key, value) ->
                        val primitive = value as? JsonPrimitive
                        val number = if (primitive == null || primitive.isString) null else primitive.doubleOrNull
                        number?.let { key to it }
                    }.toMap()
            return WellnessDto(date, values)
        }
    }
}

/** Calendar event from `GET /athlete/{id}/events`. */
@Serializable
data class EventDto(
    val id: Long,
    val category: String,
    @SerialName("start_date_local") val startDateLocal: String,
    val name: String? = null,
    @SerialName("plan_folder_id") val planFolderId: Long? = null,
    @SerialName("plan_workout_id") val planWorkoutId: Long? = null,
    /** Exclusive end of a multi-day event; absent for a single-day event. */
    @SerialName("end_date_local") val endDateLocal: String? = null,
    val description: String? = null,
    /** NORMAL, LIMITED or UNAVAILABLE on a SICK, INJURED or HOLIDAY event; written only through [AvailabilityEventDto]. */
    @SerialName("training_availability") val trainingAvailability: String? = null,
    /** Seconds. */
    @SerialName("max_training_time") val maxTrainingTime: Int? = null,
    @SerialName("can_train_sports") val canTrainSports: List<String>? = null,
    val type: String? = null,
    /** Metres. */
    val distance: Double? = null,
    /** Metres. */
    @SerialName("distance_target") val distanceTarget: Double? = null,
    @SerialName("external_id") val externalId: String? = null,
    /** A WORKOUT event's steps as intervals.icu parsed them from its description; absent when it parsed none. */
    @SerialName("workout_doc") val workoutDoc: WorkoutDocDto? = null,
)

/** The plan currently applied to an athlete, from `GET|PUT /athlete/{id}/training-plan`. */
@Serializable
data class TrainingPlanDto(
    @SerialName("athlete_id") val athleteId: String? = null,
    @SerialName("training_plan_id") val trainingPlanId: Long? = null,
    @SerialName("training_plan_start_date") val trainingPlanStartDate: String? = null,
    val timezone: String? = null,
    @SerialName("training_plan") val trainingPlan: FolderDto? = null,
)

/** Workout library folder or plan. */
@Serializable
data class FolderDto(
    val id: Long,
    val name: String,
    val type: String? = null,
    @SerialName("start_date_local") val startDateLocal: String? = null,
    @SerialName("athlete_id") val athleteId: String? = null,
    val description: String? = null,
    @SerialName("starting_ctl") val startingCtl: Int? = null,
    @SerialName("starting_atl") val startingAtl: Int? = null,
)

/** Workout inside a folder; `day` is the offset from the folder's start date. */
@Serializable
data class WorkoutDto(
    val id: Long,
    @SerialName("folder_id") val folderId: Long? = null,
    val day: Int? = null,
    val name: String? = null,
    val description: String? = null,
    val type: String? = null,
    @SerialName("workout_doc") val workoutDoc: WorkoutDocDto? = null,
)

/** Server-parsed structure of a workout description. */
@Serializable
data class WorkoutDocDto(
    val distance: Double? = null,
    val duration: Double? = null,
    val steps: List<StepDto> = emptyList(),
)

/** A leaf step, or a repeat block when `reps` and `steps` are set. */
@Serializable
data class StepDto(
    val text: String? = null,
    val distance: Double? = null,
    val duration: Double? = null,
    val reps: Int? = null,
    val steps: List<StepDto>? = null,
    val intensity: String? = null,
    val pace: PaceTargetDto? = null,
)

/** Pace target of a step: a range from [start] to [end], or one pace, [value], as a step written with a single pace has. */
@Serializable
data class PaceTargetDto(
    val start: Double? = null,
    val end: Double? = null,
    val units: String? = null,
    val value: Double? = null,
)

/** Body of `POST /athlete/{id}/folders`; `startDateLocal` has the form `YYYY-MM-DDT00:00:00`. */
@Serializable
data class FolderCreateDto(
    val type: String = "PLAN",
    val name: String,
    @SerialName("start_date_local") val startDateLocal: String,
    @SerialName("activity_types") val activityTypes: List<String> = listOf("Run"),
    @SerialName("workout_targets") val workoutTargets: List<String> = listOf("PACE"),
    val description: String? = null,
    @SerialName("starting_ctl") val startingCtl: Int? = null,
    @SerialName("starting_atl") val startingAtl: Int? = null,
)

/** Body of `POST /athlete/{id}/workouts`. */
@Serializable
data class WorkoutCreateDto(
    @SerialName("folder_id") val folderId: Long,
    val type: String = "Run",
    val day: Int,
    val name: String,
    val description: String,
)

/**
 * Body of `PUT /athlete/{id}/workouts/{workoutId}`: [day], the offset from the folder start, is sent only to move the
 * workout, and a null [description] is left out, keeping the workout's own.
 */
@Serializable
data class WorkoutUpdateDto(
    val name: String,
    val description: String?,
    val day: Int? = null,
)

/**
 * Body of `PUT /athlete/{id}/events/{eventId}`, which changes only the fields sent: a moved event's start, and its end
 * shifted alike when it has one, or a swapped event's name and description; always with the event's own plan link, so
 * it stays matched to its plan workout. Availability fields are never modelled, so never sent.
 */
@Serializable
data class EventUpdateDto(
    @SerialName("start_date_local") val startDateLocal: String? = null,
    @SerialName("end_date_local") val endDateLocal: String? = null,
    val name: String? = null,
    val description: String? = null,
    @SerialName("plan_folder_id") val planFolderId: Long?,
    @SerialName("plan_workout_id") val planWorkoutId: Long?,
)

/** The only event categories the app creates or changes in place: an illness, injury or holiday span (availability SPEC AC 127). */
@Serializable
enum class AvailabilityCategory { SICK, INJURED, HOLIDAY }

/**
 * Body of `POST /athlete/{id}/events` and `PUT /athlete/{id}/events/{eventId}` for a span event, encoded as the app reads
 * it back (availability SPEC D2, D3): [startDateLocal] is the first covered day at midnight and [endDateLocal] the day
 * after the last at midnight, an exclusive end; [trainingAvailability] (NORMAL, LIMITED or UNAVAILABLE) is always sent.
 * A null [maxTrainingTime] (seconds) or [description] is left out, and `JsonNull` sends JSON null, which clears a cap.
 * Sport limits and plan links are never modelled, so never sent.
 */
@Serializable
data class AvailabilityEventDto(
    val category: AvailabilityCategory,
    @SerialName("start_date_local") val startDateLocal: String,
    @SerialName("end_date_local") val endDateLocal: String,
    val name: String,
    @SerialName("training_availability") val trainingAvailability: String,
    @SerialName("max_training_time") val maxTrainingTime: JsonPrimitive? = null,
    val description: String? = null,
    @SerialName("external_id") val externalId: String? = null,
)

/** Body of `PUT /athlete/{id}/training-plan`; `trainingPlanStartDate` has the form `YYYY-MM-DD`. */
@Serializable
data class ApplyPlanDto(
    @SerialName("training_plan_id") val trainingPlanId: Long,
    @SerialName("training_plan_start_date") val trainingPlanStartDate: String,
)
