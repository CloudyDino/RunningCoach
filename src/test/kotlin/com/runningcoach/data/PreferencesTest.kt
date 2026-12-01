package com.runningcoach.data

import com.runningcoach.testing.TEST_API_KEY
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PreferencesTest {
    @TempDir
    lateinit var dir: Path

    private val file by lazy { dir.resolve("app-data/preferences.json") }

    private val populated =
        AppPreferences(
            ownerAthleteId = "i900001",
            coachedAthleteIds = listOf("i900002", "i900003"),
            athletes =
                mapOf(
                    "i900002" to
                        AthleteSettings(
                            volumeCeilingMeters = 80_000.0,
                            volumeCeilingSeconds = 21_600.0,
                            hardEffortActivityIds = setOf("a17"),
                            manualRaceResults = listOf(ManualRaceRecord("2026-02-01", 10_000.0, 2_700.0)),
                            injuryReports = listOf(InjuryReportRecord("2026-02-10", "Sore calf", resolvedOn = "2026-02-14")),
                            rejectedFingerprints = setOf("rule-3:abc123"),
                        ),
                ),
            plans =
                mapOf(
                    "700" to
                        PlanRecord(
                            folderId = 700,
                            ownerId = "i900001",
                            athleteId = "i900002",
                            method = "DANIELS",
                            raceDate = "2026-05-03",
                            raceDistanceMeters = 21_097.5,
                            requestedStartDate = "2026-01-05",
                            runsPerWeek = 5,
                        ),
                ),
        )

    @Test
    fun `a missing file loads defaults`() {
        assertEquals(AppPreferences(), PreferencesStore(file).load())
    }

    @Test
    fun `saved preferences load back unchanged in a new store and leave no temp file`() {
        PreferencesStore(file).save(populated)

        assertEquals(populated, PreferencesStore(file).load())
        assertEquals(listOf(file), file.parent.listDirectoryEntries())
    }

    @Test
    fun `update saves and returns the transformed preferences`() {
        val store = PreferencesStore(file)
        store.save(populated)

        val updated = store.update { it.copy(coachedAthleteIds = it.coachedAthleteIds + "i900004") }

        assertEquals(listOf("i900002", "i900003", "i900004"), updated.coachedAthleteIds)
        assertEquals(updated, PreferencesStore(file).load())
    }

    @Test
    fun `preferences built from an athlete payload with icu_api_key never contain the key`() {
        val athlete =
            IntervalsJson.decodeFromString<AthleteDto>(
                """{"id":"i900001","name":"Test Runner","icu_api_key":"$TEST_API_KEY"}""",
            )

        PreferencesStore(file).save(AppPreferences(ownerAthleteId = athlete.id))

        val text = file.readText()
        assertTrue(text.contains("i900001"), text)
        assertFalse(text.contains("icu_api_key"), text)
        assertFalse(text.contains(TEST_API_KEY), text)
    }

    @Test
    fun `the default app data directory is an absolute per-user RunningCoach directory`() {
        val appDir = defaultAppDataDir()

        assertTrue(appDir.isAbsolute, appDir.toString())
        assertEquals("RunningCoach", appDir.fileName.toString())
    }
}
