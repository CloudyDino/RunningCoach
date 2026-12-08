package com.runningcoach.domain

/**
 * What accepting a suggestion does; a suggestion without one is advisory. Only a [WorkoutEdit] depends on the edit
 * encoding and the plan's labels to be writable.
 */
sealed interface SuggestionAction {
    /** Writes the suggestion's after text to its target workout in intervals.icu. */
    data object WorkoutEdit : SuggestionAction

    /** Stores [update] in the analysed plan's record only; no request to intervals.icu (SPEC AC 85). */
    data class StoreGoal(
        val update: GoalUpdate,
    ) : SuggestionAction

    /**
     * After the user confirms, writes the threshold pace [tPaceSecPerMi] to the athlete's Run sport-settings record
     * [settingsId]. It rests on [anchor], the default anchor at the analysis, and on the setting [settingSecPerMi] then
     * read (null when unset); the write is refused when either no longer holds (SPEC AC 88, 89, 91).
     */
    data class WriteThreshold(
        val settingsId: Long,
        val tPaceSecPerMi: Double,
        val anchor: AnchorCandidate,
        val settingSecPerMi: Double?,
        val anchorFolderId: Long? = null,
    ) : SuggestionAction

    /**
     * Revises the analysed plan around the away [stretch] it was not built around: its workouts from today, or from
     * tomorrow once today's run is done, with [ops] applied, and [goal], when set, as the moved goal (SPEC AC 61–68,
     * 214). On a Race plan whose stretch's return window runs into its peak or taper, the card carries the [laterRace]
     * note, and [realignOffered] when the plan can be realigned instead (an applied plan built here, AC 77, 133).
     */
    data class ReviseForAway(
        val stretch: DateStretch,
        val ops: List<RevisionOp>,
        val goal: GoalUpdate?,
        val laterRace: LaterRaceNote? = null,
        val realignOffered: Boolean = false,
    ) : SuggestionAction

    /** Writes [proposal]'s realigned plan in place of the analysed one (SPEC AC 133, 146), once it is acceptable. */
    data class Realign(
        val proposal: RealignProposal,
    ) : SuggestionAction

    /** Writes a loose calendar workout's event in place, without changing a plan. */
    data object CalendarEdit : SuggestionAction

    /** A week card writes its individual workout edits together. */
    data object TrimWeek : SuggestionAction
}
