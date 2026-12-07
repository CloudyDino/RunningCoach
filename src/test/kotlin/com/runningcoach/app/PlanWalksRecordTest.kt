package com.runningcoach.app

import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CheckNames
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.FolderWorkout
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanVerifier
import com.runningcoach.domain.RealignOption
import com.runningcoach.domain.RealignProposal
import com.runningcoach.domain.RealignedPlan
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.Rule
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.TitleDeriver
import com.runningcoach.domain.VolumeMath
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutEncoder
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.isWalk
import com.runningcoach.domain.leaves
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.volume
import com.runningcoach.testing.IcuText
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.ui.MonthGrid
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * COR-1: a plan is measured as it was sized. One generated since QA-24 runs its easy steps longer by what its walk backs
 * took and is measured in running distance; one written before, whose record says nothing, was sized with its walk backs
 * counted and is read so, so its long runs keep their share and no rule or check finds what was not there.
 */
class PlanWalksRecordTest {
    @TempDir
    lateinit var dir: Path

    private val file get() = dir.resolve("preferences.json")

    /** A 3-run Daniels plan at 20 mi a week: a long run, a session and an easy run carrying strides each week. */
    private val plan: GeneratedPlan =
        PlanFixtures.planAt(
            PlanFixtures.requestAtMiles(DanielsMethod(), miles = 20, weeks = 12, runsPerWeek = 3, raceDistanceM = TEN_K_M),
            20 * METERS_PER_MILE,
        )

    /**
     * [plan] as the generator wrote it before QA-24, which counted the walk backs in a strides or hill-sprints run's whole
     * units: its easy step shorter by the units the walk backs added to the extra it carries.
     */
    private fun legacy(plan: GeneratedPlan): GeneratedPlan {
        val unit = 0.1 * METERS_PER_MILE
        val units = { block: RepeatBlock, walks: Boolean ->
            VolumeMath.ceilUnits(
                block.reps * block.steps.sumOf { it.volume(VolumeUnit.DISTANCE_M, walks) },
                unit,
            )
        }
        val workouts =
            plan.workouts.map { w ->
                val easy = w.steps.firstOrNull() as? LeafStep
                val distance = easy?.distanceM
                val block = w.steps.filterIsInstance<RepeatBlock>().firstOrNull { b -> b.steps.any { it.isWalk } }
                if (distance == null || block == null) return@map w
                val shorter = (units(block, true) - units(block, false)) * unit
                val steps = listOf(easy.copy(distanceM = distance - shorter)) + w.steps.drop(1)
                val name = TitleDeriver.derive(WorkoutDoc(steps), w.name, plan.spec.method.titleStyle)
                w.copy(steps = steps, name = name, description = WorkoutEncoder.encode(steps))
            }
        return plan.copy(workouts = workouts)
    }

    /** [plan] written to folder [FOLDER_ID], read back and classified as [record] says. */
    private fun analysed(
        plan: GeneratedPlan,
        record: PlanRecord?,
    ): AnalysedPlan =
        AnalysisService.classify(
            FolderSnapshot(FOLDER_ID, plan.spec.name, plan.spec.folderStart.toJavaLocalDate()),
            IcuText.readBack(plan).map { it.copy(folderId = FOLDER_ID) },
            record,
        )

    /** The plan-shape rules [read] fails, as the plan checks and the analysis judge it, held to [plan]'s spec. */
    private fun failingRules(
        read: AnalysedPlan,
        record: PlanRecord,
    ): List<String> {
        val spec = plan.spec
        return RulesEngine
            .planChecks(
                read,
                PlanFixtures.TODAY.toKotlinLocalDate(),
                spec.runsPerWeek,
                spec.volumeCeiling,
                spec.raceDate,
                spec.basis,
                DtoMapping.planIntent(record),
            ).mapNotNull { check -> check.finding?.let { "${check.rule.id}: ${it.reason}" } }
    }

    /** [read] verified as after a create, as [record] says it was built. */
    private fun verified(
        read: AnalysedPlan,
        record: PlanRecord,
    ) = PlanVerifier.preWrite(read, plan.spec.raceDate, DtoMapping.planIntent(record), PlanFixtures.TODAY.toKotlinLocalDate())

    /** Week [week]'s long run in [read]. */
    private fun longRun(
        read: AnalysedPlan,
        week: Int,
    ): Double = read.week(week).single { it.kind == WorkoutKind.LONG }.volume

    @Test
    fun `COR-1 a 3-run Daniels plan written before QA-24 reads back as sized, walk backs counted, so no rule-2 trim and its checks pass`() {
        val old = legacy(plan)
        // Its record as written before walks were stored, the plan's intent and all: nothing says how it was sized.
        val written = DtoMapping.planRecord(plan, FOLDER_ID, OWNER, ATHLETE).copy(walksCounted = null)
        PreferencesStore(file).update { it.copy(plans = mapOf("$FOLDER_ID" to written)) }
        assertFalse("walksCounted" in file.readText())
        val record = PreferencesStore(file).load().plans.getValue("$FOLDER_ID")
        assertNull(record.walksCounted)
        assertTrue(record.walksCountedIn)

        val read = analysed(old, record)

        assertTrue(read.walksCounted)
        // The reviewer's week: 20 mi with a 6.9 mi long run, within 35% only with the walk backs counted.
        val week = 2
        assertEquals(6.9, longRun(read, week) / METERS_PER_MILE, 0.01)
        assertEquals(19.94, read.weekVolume(week) / METERS_PER_MILE, 0.01)
        assertEquals(emptyList(), WorkoutClassifier.longRunShareViolations(read, DtoMapping.planIntent(record)))
        assertEquals(emptyList(), failingRules(read, record))
        assertTrue(verified(read, record).passed, verified(read, record).failing.toString())
        // Measured in running distance, as a plan generated since is, the same text breaks its long runs' share.
        val asNew = analysed(old, record.copy(walksCounted = false))
        assertEquals(19.43, asNew.weekVolume(week) / METERS_PER_MILE, 0.01)
        assertTrue(failingRules(asNew, record).any { it.startsWith("${Rule.R2.id}:") }, failingRules(asNew, record).toString())
        assertTrue(verified(asNew, record).failing.any { it.name == CheckNames.LONG_RUN })
    }

    @Test
    fun `COR-1 the same plan generated now is stored as sized in running distance and reads back as consistently`() {
        val record = DtoMapping.planRecord(plan, FOLDER_ID, OWNER, ATHLETE)
        PreferencesStore(file).update { it.copy(plans = mapOf("$FOLDER_ID" to record)) }
        val loaded = PreferencesStore(file).load().plans.getValue("$FOLDER_ID")
        assertEquals(false, loaded.walksCounted)
        assertFalse(loaded.walksCountedIn)

        val read = analysed(plan, loaded)

        assertFalse(read.walksCounted)
        val week = 2
        assertEquals(6.9, longRun(read, week) / METERS_PER_MILE, 0.01)
        // Its easy step runs what the walk backs took, so its week is the legacy plan's, in running distance.
        assertEquals(19.93, read.weekVolume(week) / METERS_PER_MILE, 0.01)
        assertEquals(emptyList(), failingRules(read, loaded))
        assertTrue(verified(read, loaded).passed, verified(read, loaded).failing.toString())
    }

    @Test
    fun `COR-1 an external plan and one without a record count walks, as before QA-24`() {
        val external = DtoMapping.planRecord(plan, FOLDER_ID, OWNER, ATHLETE).copy(origin = PlanOrigin.EXTERNAL, walksCounted = null)
        assertTrue(external.walksCountedIn)
        assertTrue(analysed(legacy(plan), external).walksCounted)
        assertTrue(analysed(legacy(plan), null).walksCounted)
    }

    @Test
    fun `COR-1 an Away revision and a shift keep the replaced plan's measure, as they keep its workouts`() {
        val generated = DtoMapping.planRecord(plan, FOLDER_ID, OWNER, ATHLETE)
        val first =
            plan.spec.startDate
                .toJavaLocalDate()
                .plusWeeks(4)
        val accepted = SuggestionAction.ReviseForAway(DateStretch(first.plusDays(2), first.plusDays(4)), emptyList(), null)
        val lastRun = listOf(FolderWorkout(7, first.plusWeeks(1).toKotlinLocalDate(), "Easy", "- E 3mi"))
        for (replaced in listOf(generated.copy(walksCounted = null), generated)) {
            val read = analysed(if (replaced.walksCounted == null) legacy(plan) else plan, replaced)
            val revised =
                RevisionService.revisedRecord(
                    replaced,
                    read,
                    REVISED_ID,
                    mondayOnOrBefore(first),
                    first,
                    PlanFixtures.TODAY,
                    lastRun,
                    accepted,
                    null,
                    3,
                    ATHLETE,
                    OWNER,
                )
            val proposal =
                RealignProposal(
                    realigned = RealignedPlan.Shifted(read),
                    intent = DtoMapping.planIntent(replaced),
                    diff = emptyList(),
                    failingChecks = emptyList(),
                    options = listOf(RealignOption.REBUILD, RealignOption.SHIFT_LATER),
                    option = RealignOption.SHIFT_LATER,
                    raceDate = null,
                    notes = emptyList(),
                    goal = null,
                    layoff = null,
                    basis = plan.spec.basis,
                )
            val shifted = RevisionService.shiftedRecord(replaced, proposal, REVISED_ID, ATHLETE, OWNER)

            assertEquals(replaced.walksCounted, revised.walksCounted)
            assertEquals(replaced.walksCounted, shifted.walksCounted)
            // The revised folder's AfterCreate check reads its workouts, the replaced plan's, as they were sized.
            assertTrue(verified(read, revised).passed, verified(read, revised).failing.toString())
        }
    }

    @Test
    fun `COR-1 the calendar and the Dashboard measure a plan's chips as its record says, so its weeks read alike everywhere`() {
        val old = legacy(plan)
        val legacyRecord = DtoMapping.planRecord(plan, FOLDER_ID, OWNER, ATHLETE).copy(walksCounted = null)
        val read = analysed(old, legacyRecord)
        val strides = read.workouts.first { it.hasStrides }
        val events =
            read.workouts.map {
                CalendarEvent(
                    it.workout.id,
                    CalendarEvent.WORKOUT,
                    it.date,
                    it.workout.name,
                    FOLDER_ID,
                    it.workout.id,
                )
            }
        val chip = { walksCounted: Boolean ->
            MonthGrid
                .entries(
                    events,
                    emptyList(),
                    read.workouts.associate { it.workout.id to it.workout },
                    PlanFixtures.TODAY.toKotlinLocalDate(),
                    walksCounted = walksCounted,
                ).single { it.workout?.id == strides.workout.id }
                .plannedDistanceM!!
        }
        val walks =
            strides.workout.doc!!
                .leaves()
                .filter { it.isWalk }
                .sumOf { it.volume(VolumeUnit.DISTANCE_M, walksCounted = true) }

        assertTrue(walks > 0.0)
        assertEquals(chip(false) + walks, chip(legacyRecord.walksCountedIn), 1e-6)
    }

    private companion object {
        const val FOLDER_ID = 4242L
        const val OWNER = "i900001"
        const val ATHLETE = "i900001"
        const val REVISED_ID = 4343L
    }
}
