package com.runningcoach.app

import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanVerifier
import com.runningcoach.testing.IcuText
import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** QA-6: the unit a plan is written in, as its record stores it and the analysis reads it, old mile plans included. */
class PlanUnitRecordTest {
    @TempDir
    lateinit var dir: Path

    private val file get() = dir.resolve("preferences.json")

    private fun plan(unit: DistanceUnit): GeneratedPlan {
        val request =
            PlanFixtures
                .requestAtMiles(DanielsMethod(), miles = 30, weeks = 12, runsPerWeek = 5, raceDistanceM = 10_000.0)
                .copy(distanceUnit = unit)
        return PlanFixtures.planAt(request, assertNotNull(PlanRequestValidator.defaultCeiling(request)))
    }

    /** [plan] written to folder [FOLDER_ID], read back from intervals.icu and analysed as its stored [record] says. */
    private fun analysed(
        plan: GeneratedPlan,
        record: PlanRecord,
    ) = AnalysisService.classify(
        FolderSnapshot(FOLDER_ID, plan.spec.name, plan.spec.folderStart),
        IcuText.readBack(plan).map { it.copy(folderId = FOLDER_ID) },
        record,
    )

    @Test
    fun `a km plan's record stores KM, reads back as KM, and its read-back verifies in km`() {
        val plan = plan(DistanceUnit.KM)
        val record = DtoMapping.planRecord(plan, FOLDER_ID, OWNER, ATHLETE)
        PreferencesStore(file).update { it.copy(plans = mapOf("$FOLDER_ID" to record)) }

        val loaded = PreferencesStore(file).load().plans.getValue("$FOLDER_ID")
        assertEquals("KM", loaded.distanceUnit)
        assertEquals(DistanceUnit.KM, loaded.planUnit)
        val read = analysed(plan, loaded)
        assertEquals(DistanceUnit.KM, read.distanceUnit)
        val report = PlanVerifier.preWrite(read, plan.spec.raceDate, DtoMapping.planIntent(loaded), PlanFixtures.TODAY)
        assertTrue(report.passed, report.failing.toString())
    }

    @Test
    fun `a mile plan written before units were stored stays a mile plan for a runner who now shows kilometres`() {
        val plan = plan(DistanceUnit.MI)
        Files.createDirectories(file.parent)
        file.writeText(
            """
            {"ownerAthleteId": "$OWNER", "coachedAthleteIds": [],
             "plans": {"$FOLDER_ID": {"folderId": $FOLDER_ID, "ownerId": "$OWNER", "athleteId": "$ATHLETE", "method": "DANIELS",
                                      "raceDate": "${plan.spec.raceDate}", "raceDistanceMeters": 10000.0,
                                      "requestedStartDate": "${plan.spec.startDate}", "origin": "GENERATED"}},
             "display": {"units": "KILOMETRES", "theme": "DARK"}}
            """.trimIndent(),
        )
        val old = PreferencesStore(file).load().plans.getValue("$FOLDER_ID")

        assertNull(old.distanceUnit)
        assertEquals(DistanceUnit.MI, old.planUnit)
        assertNull(DtoMapping.planRecord(plan, FOLDER_ID, OWNER, ATHLETE).distanceUnit)
        val read = analysed(plan, old)
        assertEquals(DistanceUnit.MI, read.distanceUnit)
        val report = PlanVerifier.preWrite(read, plan.spec.raceDate, DtoMapping.planIntent(old), PlanFixtures.TODAY)
        assertTrue(report.passed, report.failing.toString())
    }

    private companion object {
        const val FOLDER_ID = 4_100L
        const val OWNER = "i900001"
        const val ATHLETE = "i900002"
    }
}
