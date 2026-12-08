package com.runningcoach.app

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.Realigner
import com.runningcoach.domain.Suggestion
import kotlinx.datetime.LocalDate

/**
 * One analysis of [folderId] (null when none) among the owner's [folders]. [accept] is null with no folder or an unknown
 * method; without [fullyLabelled] (`WorkoutClassifier.isFullyLabelled`) every suggestion is advisory. [record] is the
 * folder's stored record, whose goal the plan view shows and edits; null for a folder the app has none for, which
 * therefore has nowhere to keep a goal. [today] is the athlete's today the analysis ran on. [realignableInput] is what
 * the analysis read, from which the Realign card realigns the plan (SPEC AC 133, 139), set only when the plan can be
 * realigned ([Realigner.realignable]). [appliedFolderId] is the athlete's applied plan as the analysis read it, null for none.
 */
data class AnalysisContext(
    val folders: List<FolderSnapshot>,
    val folderId: Long?,
    val methodKnown: Boolean,
    val suggestions: List<Suggestion>,
    val accept: AcceptContext?,
    val fullyLabelled: Boolean,
    val activeInjury: InjuryReport?,
    val record: PlanRecord? = null,
    val today: LocalDate,
    val realignableInput: AnalysisInput? = null,
    val appliedFolderId: Long? = null,
    val calendar: CalendarCheck? = null,
)

data class CalendarCheck(
    val upcoming: Int,
    val unreadable: List<CalendarEvent>,
    val withPlan: Boolean,
    val analysedSettings: AthleteSettings,
    val appliedFolderId: Long? = null,
    val analysedToday: LocalDate? = null,
)
