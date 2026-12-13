package com.runningcoach.ui

import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanType
import kotlinx.coroutines.Job
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate

/** Actions used by the shared generator form and preview. */
interface GeneratorActions {
    fun setMethod(method: MethodId)

    fun setPlanType(type: PlanType)

    fun setDownWeeks(every: Int?)

    fun leave(field: String)

    fun setBaseWeeks(text: String)

    fun setPostRaceDistance(distanceM: Double)

    fun setPostRaceDate(date: LocalDate)

    fun handOff(type: PlanType): Job

    fun setName(name: String)

    fun setRaceDate(date: LocalDate)

    fun setRaceDistance(distanceM: Double): Job

    fun setStartDate(date: LocalDate)

    fun setRunsPerWeek(runs: Int)

    fun setGoalTime(text: String)

    fun toggleUnavailableDay(day: DayOfWeek)

    fun setLongRunDay(day: DayOfWeek)

    fun selectAnchor(anchor: AnchorCandidate)

    fun startSelectable(date: LocalDate): Boolean

    fun raceSelectable(date: LocalDate): Boolean

    fun manualRaceSelectable(date: LocalDate): Boolean

    fun setCeilingIn(
        text: String,
        perUnit: Double,
    ): Job

    fun setCurrentVolumeIn(
        text: String,
        perUnit: Double,
    )

    fun setRecentLongestRunIn(
        text: String,
        perUnit: Double,
    )

    fun setStartingFitness(text: String)

    fun setStartingFatigue(text: String)

    fun toggleHardEffort(activityId: String): Job

    fun addManualRace(
        date: LocalDate,
        distanceM: Double,
        timeSec: Double,
    ): Job

    fun selectWeek(index: Int)

    fun createOnly(): Job

    fun createAndApply(): Job
}
