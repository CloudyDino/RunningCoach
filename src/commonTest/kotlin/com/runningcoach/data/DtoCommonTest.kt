package com.runningcoach.data

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class DtoCommonTest {
    @Test
    fun activitySummaryReadsIntervalsTrainingLoadFromTheUpstreamField() {
        val activity =
            IntervalsJson.decodeFromString<ActivityDto>(
                """{"id":"run","start_date_local":"2026-03-02T07:00:00","icu_training_load":42.5}""",
            )

        assertEquals(42.5, activity.icuTrainingLoad)
        val encoded = IntervalsJson.parseToJsonElement(IntervalsJson.encodeToString(ActivityDto.serializer(), activity)).jsonObject
        assertEquals(42.5, encoded["icu_training_load"]?.toString()?.toDouble())
    }

    @Test
    fun eventUpdateKeepsPlanLinksAndOmitsUnchangedFields() {
        val body = EventUpdateDto(startDateLocal = "2026-03-02T00:00:00", planFolderId = 12, planWorkoutId = 34)
        val json = IntervalsJson.parseToJsonElement(IntervalsJson.encodeToString(EventUpdateDto.serializer(), body)).jsonObject
        assertEquals(
            IntervalsJson.parseToJsonElement(
                """{"start_date_local":"2026-03-02T00:00:00","plan_folder_id":12,"plan_workout_id":34}""",
            ),
            json,
        )
        assertFalse("training_availability" in json)
    }

    @Test
    fun availabilityCanClearACapWithoutSendingPlanLinks() {
        val body =
            AvailabilityEventDto(
                AvailabilityCategory.SICK,
                "2026-03-02T00:00:00",
                "2026-03-03T00:00:00",
                "Sick",
                "UNAVAILABLE",
                JsonNull,
            )
        val json = IntervalsJson.parseToJsonElement(IntervalsJson.encodeToString(AvailabilityEventDto.serializer(), body)).jsonObject
        assertEquals(JsonNull, json["max_training_time"])
        assertFalse("plan_folder_id" in json)
        assertFalse("plan_workout_id" in json)
    }

    @Test
    fun wellnessDropsNonNumericFields() {
        val input = IntervalsJson.parseToJsonElement("""{"id":"2026-03-02","restingHR":48,"note":"48","empty":null}""").jsonObject
        assertEquals(WellnessDto("2026-03-02", mapOf("restingHR" to 48.0)), WellnessDto.fromJson(input))
    }
}
