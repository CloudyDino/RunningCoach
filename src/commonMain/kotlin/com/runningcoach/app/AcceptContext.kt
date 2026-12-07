package com.runningcoach.app

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.TrainingMethod
import kotlinx.datetime.LocalDate

/**
 * What an Accept on the analysed folder needs: the read-back inputs (`VerificationScope.AfterAccept`), and the analysed
 * workouts, start date, settings and record, so an Accept after any of them changed is refused. [athleteBasis] is the
 * athlete's basis the analysis read, which a revised plan's record stores (SPEC AC 72), and [runsPerWeek] the weekly
 * runs rule 1 judged the plan by, which its levels are rebuilt with (AC 219).
 */
data class AcceptContext(
    val folderId: Long,
    val method: TrainingMethod,
    val raceDate: LocalDate?,
    val expectedWorkoutCount: Int,
    val preEditLongRunFlagged: Int,
    val preEditStartDate: LocalDate?,
    val analysedWorkouts: List<PlanWorkout>,
    val analysedSettings: AthleteSettings = AthleteSettings(),
    val analysedRecord: PlanRecord? = null,
    val athleteBasis: ProgressionBasis? = null,
    val runsPerWeek: Int = 1,
    val analysedToday: LocalDate? = null,
)

/** The settings an Accept must find unchanged: all but the rejected fingerprints, which only hide other suggestions. */
fun AthleteSettings.forAccept(): AthleteSettings = copy(rejectedFingerprints = emptySet())
