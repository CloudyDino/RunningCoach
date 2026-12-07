package com.runningcoach.app

import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.CheckNames
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanVerifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.testing.IcuText
import com.runningcoach.testing.PlanFixtures
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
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
        paceUnits: String? = null,
    ) = AnalysisService.classify(
        FolderSnapshot(FOLDER_ID, plan.spec.name, plan.spec.folderStart.toJavaLocalDate()),
        IcuText.readBack(plan, paceUnits).map { it.copy(folderId = FOLDER_ID) },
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
        val report = PlanVerifier.preWrite(read, plan.spec.raceDate, DtoMapping.planIntent(loaded), PlanFixtures.TODAY.toKotlinLocalDate())
        assertTrue(report.passed, report.failing.toString())
    }

    @Test
    fun `batch B COR-2 a km plan whose per-km paces intervals_icu returns in secs per mile still verifies`() {
        val plan = plan(DistanceUnit.KM)
        val record = DtoMapping.planRecord(plan, FOLDER_ID, OWNER, ATHLETE)

        for (units in listOf("secs/mi", "secs/500m")) {
            val read = analysed(plan, record, units)
            val report =
                PlanVerifier.preWrite(
                    read,
                    plan.spec.raceDate,
                    DtoMapping.planIntent(record),
                    PlanFixtures.TODAY.toKotlinLocalDate(),
                )
            assertTrue(report.passed, "$units: ${report.failing}")
        }
        // Units it cannot read fail the pace check by name, never pass with the target gone.
        val unread =
            analysed(plan, record, "secs/km").let { read ->
                read.copy(
                    workouts =
                        read.workouts.map { w ->
                            val doc = w.workout.doc ?: return@map w
                            val steps =
                                doc.steps.map { n ->
                                    (n as? LeafStep)?.takeIf { it.pace != null }?.copy(pace = null, unreadPaceUnits = "%pace")
                                        ?: n
                                }
                            w.copy(workout = w.workout.copy(doc = WorkoutDoc(steps)))
                        },
                )
            }
        val failed =
            PlanVerifier.preWrite(unread, plan.spec.raceDate, DtoMapping.planIntent(record), PlanFixtures.TODAY.toKotlinLocalDate())
        val pace = failed.failing.single { it.name == CheckNames.PACE_TARGET }
        assertTrue("units not understood: \"%pace\"" in pace.detail, pace.detail)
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
                                      "requestedStartDate": "${plan.spec.startDate.toJavaLocalDate()}", "origin": "GENERATED"}},
             "display": {"units": "KILOMETRES", "theme": "DARK"}}
            """.trimIndent(),
        )
        val old = PreferencesStore(file).load().plans.getValue("$FOLDER_ID")

        assertNull(old.distanceUnit)
        assertEquals(DistanceUnit.MI, old.planUnit)
        assertNull(DtoMapping.planRecord(plan, FOLDER_ID, OWNER, ATHLETE).distanceUnit)
        val read = analysed(plan, old)
        assertEquals(DistanceUnit.MI, read.distanceUnit)
        val report = PlanVerifier.preWrite(read, plan.spec.raceDate, DtoMapping.planIntent(old), PlanFixtures.TODAY.toKotlinLocalDate())
        assertTrue(report.passed, report.failing.toString())
    }

    private companion object {
        const val FOLDER_ID = 4_100L
        const val OWNER = "i900001"
        const val ATHLETE = "i900002"
    }
}
