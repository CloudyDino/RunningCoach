package com.runningcoach.app

import com.runningcoach.data.DeletedWorkoutRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.FolderWorkout
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.domain.RealignOption
import com.runningcoach.domain.RealignProposal
import com.runningcoach.domain.RealignedPlan
import com.runningcoach.domain.Revisable
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.folderWorkouts
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.rules.LayoffRule
import com.runningcoach.testing.IcuText
import com.runningcoach.testing.PlanFixtures
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinLocalDateTime
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A plan record's deleted workouts (availability SPEC AC 111, 114, 117, 118): every reader of the plan leaves out a
 * workout the calendar's "Delete workout" deleted, its folder still holding it or not, and no revised or shifted plan
 * carries a deletion over.
 */
class PlanDeletionRecordTest {
    private val plan =
        PlanFixtures.planAt(
            PlanFixtures.requestAtMiles(DanielsMethod(), miles = 20, weeks = 12, runsPerWeek = 3, raceDistanceM = TEN_K_M),
            20 * METERS_PER_MILE,
        )
    private val folder = FolderSnapshot(FOLDER_ID, plan.spec.name, plan.spec.folderStart.toJavaLocalDate())
    private val written = IcuText.readBack(plan).map { it.copy(folderId = FOLDER_ID) }
    private val generated = DtoMapping.planRecord(plan, FOLDER_ID, OWNER, ATHLETE)
    private val whole = AnalysisService.classify(folder, written, generated)

    // A week-4 easy run whose calendar event is gone while its folder workout is not (the folder delete failed).
    private val deleted = whole.week(DELETED_WEEK).first { it.kind == WorkoutKind.EASY }
    private val record =
        generated.copy(
            deletedWorkouts =
                mapOf(deleted.workout.id to DeletedWorkoutRecord("${deleted.date}", ATHLETE, EVENT_ID, DeletionState.EVENT_REMOVED)),
        )

    @Test
    fun `AC 111, 114 and 118 the plan as read leaves the deleted workout out, its week's volume and the workouts a shift writes`() {
        val read = AnalysisService.classify(folder, written, record)

        assertEquals(whole.workouts.size - 1, read.workouts.size)
        assertTrue(read.workouts.none { it.workout.id == deleted.workout.id })
        // Its date is a rest day of the plan, and its week is planned without it, as the too-hard check sums it.
        assertTrue(read.workouts.none { it.date == deleted.date })
        assertEquals(whole.weekVolume(DELETED_WEEK) - deleted.volume, read.weekVolume(DELETED_WEEK), 1e-6)
        // A shifted realign writes the plan as read.
        assertEquals(whole.folderWorkouts().size - 1, read.folderWorkouts().size)
        assertTrue(read.folderWorkouts().none { it.date == deleted.date })
    }

    @Test
    fun `AC 118 once its date has passed, the layoff rule counts a deleted workout's date as a plan rest day, never missed`() {
        // Every other planned run before the day after the deleted one was run; the deleted one's date has no run.
        val today = deleted.date.toJavaLocalDate().plusDays(1)
        val runs =
            whole.workouts
                .filter { it.date < today.toKotlinLocalDate() && it.workout.id != deleted.workout.id }
                .map {
                    RunActivity(
                        "r${it.workout.id}",
                        it.date
                            .toJavaLocalDate()
                            .atTime(7, 0)
                            .toKotlinLocalDateTime(),
                        "Run",
                        5000.0,
                        1800,
                        1800,
                        false,
                        null,
                    )
                }
        val input = { plan: AnalysedPlan ->
            AnalysisInput(
                today = today,
                plan = plan,
                methodKnown = true,
                runsPerWeek = 3,
                volumeCeiling = null,
                activities = runs,
                activitiesFrom =
                    plan.workouts
                        .first()
                        .date
                        .toJavaLocalDate(),
                wellness = emptyList(),
                injuryReports = emptyList(),
                anchorVdot = null,
                thresholdPaceSetting = null,
                raceDate = null,
                completedWorkouts = emptyList(),
                rejectedFingerprints = emptySet(),
                revisable = Revisable.YES,
            )
        }
        val missedDays = { plan: AnalysedPlan ->
            LayoffRule.missedStretches(input(plan)).flatMap { it.dates.map { date -> date.toJavaLocalDate() } }
        }

        assertTrue(deleted.date.toJavaLocalDate() !in missedDays(AnalysisService.classify(folder, written, record)))
        // Read with the workout, its date is a planned run not done: missed.
        assertTrue(deleted.date.toJavaLocalDate() in missedDays(whole))
    }

    @Test
    fun `AC 117 a revised or shifted plan's record holds no deletion, and no preview lists a dropped Deleted workout deviation`() {
        val read = AnalysisService.classify(folder, written, record)
        val first =
            plan.spec.startDate
                .toJavaLocalDate()
                .plusWeeks(4)
        val accepted = SuggestionAction.ReviseForAway(DateStretch(first.plusDays(2), first.plusDays(4)), emptyList(), null)
        val revised =
            RevisionService.revisedRecord(
                record,
                read,
                REVISED_ID,
                mondayOnOrBefore(first),
                first,
                PlanFixtures.TODAY,
                listOf(FolderWorkout(7, first.plusWeeks(1).toKotlinLocalDate(), "Easy", "- E 3mi")),
                accepted,
                null,
                3,
                ATHLETE,
                OWNER,
            )
        val proposal =
            RealignProposal(
                realigned = RealignedPlan.Shifted(read),
                intent = DtoMapping.planIntent(record),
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
        val shifted = RevisionService.shiftedRecord(record, proposal, REVISED_ID, ATHLETE, OWNER)

        assertEquals(emptyMap(), revised.deletedWorkouts)
        assertEquals(emptyMap(), shifted.deletedWorkouts)
        val kept = AcceptedDeviation(1, first, "Long run within its share of each week", first, "Short week")
        val forDeleted = kept.copy(workoutId = 2, reason = PlanDeviations.DELETION_REASON)
        assertEquals(listOf(PlanDeviations.droppedNote(kept)), PlanDeviations.droppedNotes(listOf(forDeleted, kept)))
    }

    private companion object {
        const val FOLDER_ID = 4242L
        const val REVISED_ID = 4343L
        const val OWNER = "i900001"
        const val ATHLETE = "i900001"
        const val EVENT_ID = 9100L
        const val DELETED_WEEK = 3
    }
}
