package com.runningcoach.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PreferenceRecordsCommonTest {
    @Test
    fun legacyAwayIdsMatchDesktopForAsciiAndUnicode() {
        assertEquals(
            "ff67106b-2991-35f0-8984-8957d9478b3a",
            AwayPeriodRecord("2027-04-01", "2027-04-01").stableId(0),
        )
        assertEquals(
            "e9238994-b6e5-3254-b8e2-32d8d435cf39",
            AwayPeriodRecord("2026-02-28", "2026-03-02", "LIMITED", 45, "Tréning").stableId(4),
        )
        assertEquals(
            AwayPeriodRecord("2027-04-01", "2027-04-01", note = "A?B").stableId(0),
            AwayPeriodRecord("2027-04-01", "2027-04-01", note = "A\uD800B").stableId(0),
        )
    }

    @Test
    fun freshAwayIdsAreDistinctVersionFourUuids() {
        val pattern = Regex("""[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}""")
        val ids = List(3) { AwayPeriodRecord.newId() }
        assertTrue(ids.all { pattern.matches(it) })
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun storedDatesRequireAValidIsoDate() {
        listOf("2024-02-29", "2026-12-31", "2000-02-29", "0000-01-01", "-0001-12-31", "+10000-01-01").forEach {
            assertTrue(isValidStoredDate(it), it)
        }
        listOf("2023-02-29", "1900-02-29", "2026-13-01", "2026-01-32", "2026-1-01", "10000-01-01", "").forEach {
            assertFalse(isValidStoredDate(it), it)
        }
    }

    @Test
    fun safetyRecordsRoundTripWithLegacyIds() {
        val preferences =
            AppPreferences(
                ownerAthleteId = "i1",
                athletes = mapOf("i2" to AthleteSettings(awayPeriods = listOf(AwayPeriodRecord("2027-04-01", "2027-04-01")))),
                plans =
                    mapOf(
                        "700" to
                            PlanRecord(
                                folderId = 700,
                                ownerId = "i1",
                                athleteId = "i2",
                                method = "DANIELS",
                                movedEvents = mapOf(9L to MovedEventRecord(10L, "i2")),
                                movedWorkouts = mapOf(10L to "2026-02-01"),
                                acceptedDeviations = listOf(AcceptedDeviationRecord(10, "2026-02-01", "rule", null, "reason")),
                                deletedWorkouts = mapOf(11L to DeletedWorkoutRecord("2026-02-02", "i2", 12L, DeletionState.PENDING)),
                            ),
                    ),
            ).withAwayPeriodIds()
        val encoded = PreferencesJson.encodeToString(AppPreferences.serializer(), preferences)
        assertEquals(preferences, PreferencesJson.decodeFromString(AppPreferences.serializer(), encoded))
        val awayId =
            preferences
                .settings("i2")
                .awayPeriods
                .single()
                .id
        assertEquals("ff67106b-2991-35f0-8984-8957d9478b3a", awayId)
    }
}
