package com.runningcoach.ui

import com.runningcoach.app.CalendarCheck
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.RevisionService
import com.runningcoach.app.shortReason
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.DATE_LOCALE
import com.runningcoach.domain.DAY_MONTH
import com.runningcoach.domain.ProposedChange
import com.runningcoach.domain.RealignOption
import com.runningcoach.domain.RealignProposal
import com.runningcoach.domain.Rule
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.ThresholdBasis
import com.runningcoach.domain.WORKOUT_ADVISORY_NOTICE
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.countOf
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.formatOneDecimal
import java.time.format.TextStyle

/** What the threshold confirmation must say about what changes and what does not (SPEC AC 88). */
internal const val THRESHOLD_CONFIRM_TEXT =
    "Workouts carry explicit pace ranges and will not change. Zone colouring of past runs will change."

/** An Away or Realign card's line while what its Apply replaces couldn't be read, so Apply stays off. */
internal const val REPLACE_UNREAD = "Couldn't read your calendar; Analyse again."

/** An Away or Realign card's note once Apply found the calendar changed since the card was shown, and wrote nothing. */
internal const val CALENDAR_CHANGED = "Your calendar changed since this was shown. Check the updated card, then Apply."

/**
 * What Apply on an Away or Realign card does, as [info] read it (SPEC AC 69, 146): "Applying rewrites "Spring 10K" from
 * Thu 10 Dec in Alex Rivera's intervals.icu: 12 planned workouts replaced." for [athleteName]. Without the athlete's
 * time zone nothing is deleted, and it says so.
 */
internal fun applyRewritesText(
    info: ReplaceInfo,
    athleteName: String?,
): String {
    val plan = "Applying rewrites \"${info.currentPlanName}\""
    val where = "in ${calendarOf(athleteName).removeSuffix(" calendar")} intervals.icu"
    val from = info.deleteFrom ?: return "$plan $where. $OLD_WORKOUTS_KEPT_NO_TIMEZONE"
    val replaced = countOf(info.futureWorkoutEventCount, "planned workout")
    return "$plan from ${from.format(Dates.weekdayDayMonth)} $where: $replaced replaced."
}

/** What the Suggestions page says once about calendar workouts that are not part of a plan (DOMAIN "Calendar workouts"). */
internal const val NOT_PART_OF_A_PLAN = "Not part of a plan: method-specific checks don't apply"

/** The muted line a calendar workout's card shows above its citation. */
internal const val CALENDAR_CARD_NOTE = "Calendar workout, not part of a plan: Accept edits this workout on the calendar only."

/** The muted line a calendar week card shows above its citation: Accept edits each workout it lists, and nothing else. */
internal const val CALENDAR_WEEK_CARD_NOTE =
    "Calendar workouts, not part of a plan: Accept edits each workout listed on the calendar only, all at once."

/**
 * The Suggestions page's line on the calendar workouts [check] read: that they are not part of a plan, how many from today
 * were checked against the athlete's recent running and how, and, beside a plan, that they count as extra load.
 */
internal fun calendarNoticeText(check: CalendarCheck): String {
    val read = countOf(check.upcoming - check.unreadable.size, "upcoming calendar workout")
    val how =
        if (check.withPlan) {
            "$read beside your plan count as extra load on its weeks and are checked against your recent running"
        } else {
            "$read checked against your recent running: weekly volume, long runs, hard days, time off and paces"
        }
    return "$NOT_PART_OF_A_PLAN. $how. Accept edits that calendar workout in place."
}

/** The line naming [unreadable] calendar workouts whose steps couldn't be read, so they were skipped; null with none. */
internal fun unreadableText(unreadable: List<CalendarEvent>): String? {
    if (unreadable.isEmpty()) return null
    val named = unreadable.sortedBy { it.date }.joinToString("; ") { "${it.date.format(Dates.weekdayDayMonth)} \"${it.name}\"" }
    val skipped = if (unreadable.size == 1) "it was" else "they were"
    return "Couldn't read ${countOf(unreadable.size, "calendar workout")}, so $skipped skipped: $named. Give each step a " +
        "distance or a time in intervals.icu to have it checked."
}

/** The muted line under [s]'s row title: its short reason, led by "Calendar workout" for a calendar workout's. */
internal fun rowDetail(s: Suggestion): String = if (s.calendarWorkout) "Calendar workout · ${shortReason(s)}" else shortReason(s)

/** The card's main button: Accept, or none for an advisory. */
internal enum class CardButton { ACCEPT, NONE }

/** The main button for [s], decided by its action alone. */
internal fun cardButton(s: Suggestion): CardButton =
    when (s.action) {
        null -> CardButton.NONE
        SuggestionAction.WorkoutEdit, is SuggestionAction.StoreGoal, is SuggestionAction.WriteThreshold,
        is SuggestionAction.ReviseForAway, is SuggestionAction.Realign, SuggestionAction.CalendarEdit, SuggestionAction.TrimWeek,
        -> CardButton.ACCEPT
    }

/**
 * [s]'s plain-language title, on its card and in the dashboard preview, with volumes in the user's display [units]
 * (SPEC AC 117): the verb of the change it proposes, the target's weekday and kind, and the key change, as in "Trim
 * Tuesday's easy run to 3.4 mi". A threshold card states the pace change, an Away card its stretch ("Away 10 Mar – 16
 * Mar", SPEC AC 62); an advisory with its own [Suggestion.title] states it; a suggestion with no proposed workout
 * states its value change, else the reason's first sentence.
 */
internal fun cardTitle(
    s: Suggestion,
    units: Units,
): String {
    s.threshold?.let { return "Run threshold pace ${pace(it.settingSecPerMi, units)} → ${units.pace(it.tPaceSecPerMi)}" }
    (s.action as? SuggestionAction.ReviseForAway)?.stretch?.let { (first, last) ->
        return "Away ${first.format(DAY_MONTH)} – ${last.format(DAY_MONTH)}"
    }
    s.title?.let { return it }
    val after = s.after
    if (s.before == null || after == null) {
        return if (s.currentValue != null && s.proposedValue != null) "${s.currentValue} → ${s.proposedValue}" else shortReason(s)
    }
    val kind = kindName(s.targetKind)
    val workout = s.targetDate?.let { "${it.dayOfWeek.getDisplayName(TextStyle.FULL, DATE_LOCALE)}'s $kind" } ?: "the $kind"
    val volume = s.afterVolume?.let { v -> s.volumeUnit?.let { units.volume(it, v) } } ?: after.name
    val title =
        when (s.change) {
            ProposedChange.TRIM -> "trim $workout to $volume"
            ProposedChange.SHORTEN -> "shorten $workout to $volume"
            ProposedChange.EASE -> "ease $workout to $volume"
            ProposedChange.EASE_SESSION -> "ease $workout to ${after.name}"
            ProposedChange.RUN_AT_T -> "run $workout at T pace"
            ProposedChange.RUN_EASY -> "run $workout easy"
            ProposedChange.DROP_HILLS -> "drop the hill sprints from $workout"
            ProposedChange.REPACE -> "run $workout at your current paces"
            null -> "change $workout to ${after.name}"
        }
    return title.replaceFirstChar { it.uppercase() }
}

/** How a title names a workout of [kind]. */
private fun kindName(kind: WorkoutKind?): String =
    when (kind) {
        WorkoutKind.EASY -> "easy run"
        WorkoutKind.LONG -> "long run"
        WorkoutKind.QUALITY -> "session"
        WorkoutKind.RACE -> "race"
        null -> "workout"
    }

/** How the card's meta line names [s]'s rule, from its rule's entry in the rule table. */
private fun ruleLabel(s: Suggestion): String = Rule.of(s.ruleId)?.label ?: s.ruleId

/** [s]'s category tag, from its rule's entry in the rule table (SPEC AC 120). */
internal fun categoryTag(s: Suggestion): String = Rule.of(s.ruleId)?.category ?: s.ruleId

/**
 * The muted line under [s]'s title. [onCard], the card's meta line (SPEC AC 120): its rule, its target's date when it
 * has one, and "advisory" unless writable, as in "§6 rule 3 · Thu 10 Dec". Otherwise the dashboard preview's (SPEC AC
 * 107): its short reason and whether it can be accepted.
 */
internal fun suggestionMeta(
    s: Suggestion,
    onCard: Boolean = false,
): String {
    val acceptance = if (s.writable) ACTIONABLE else ADVISORY
    return if (onCard) {
        listOfNotNull(ruleLabel(s), s.targetDate?.format(Dates.weekdayDayMonth), acceptance.takeUnless { s.writable }).joinToString(" · ")
    } else {
        "${shortReason(s)} · $acceptance"
    }
}

private const val ACTIONABLE = "actionable"
private const val ADVISORY = "advisory"

/**
 * The notice on advisory card [s]: why it cannot be accepted when the card says ([Suggestion.advisoryReason]), else where
 * its change can be made instead (SU-6), from its rule's entry in the rule table.
 */
internal fun advisoryNotice(s: Suggestion): String =
    s.advisoryReason?.let { "Advisory only: $it." } ?: Rule.of(s.ruleId)?.advisoryNotice ?: WORKOUT_ADVISORY_NOTICE

/**
 * The lines under a threshold card's title (SPEC AC 87), in [units]: its anchor, and the analysed plan's own T band
 * when the plan has one. The current setting and the anchor's T pace are in the title.
 */
internal fun thresholdBasisLines(
    basis: ThresholdBasis,
    units: Units,
): List<String> =
    listOfNotNull(
        "Anchor: ${basis.anchorName}, ${basis.anchorDate.format(Dates.dayMonthYear)}, ${distanceLabel(basis.distanceM, units)} in " +
            "${formatDuration(basis.timeSec.toLong())} (VDOT ${formatOneDecimal(basis.vdot)})",
        basis.planTPace?.let { "Plan's T pace ${units.paceRange(it.fastSecPerMi, it.slowSecPerMi)}" },
    )

/** The confirmation of threshold [write]: the change in [units], then what it does to workouts and past runs. */
internal fun thresholdConfirmText(
    write: SuggestionAction.WriteThreshold,
    units: Units,
): String =
    "intervals.icu's Run threshold pace, shared by Run, TrailRun and VirtualRun, changes from ${pace(write.settingSecPerMi, units)} " +
        "to ${units.pace(write.tPaceSecPerMi)}. $THRESHOLD_CONFIRM_TEXT"

/** [secPerMi] in [units], or "not set". */
private fun pace(
    secPerMi: Double?,
    units: Units,
): String = secPerMi?.let(units::pace) ?: "not set"

/**
 * The lines under an Away card's diff: its own [Suggestion.notes], such as its goal line, and its later-race note with
 * the earliest race date (SPEC AC 77). What Apply writes is [applyRewritesText]'s.
 */
internal fun awayCardNotes(s: Suggestion): List<String> =
    s.notes + listOfNotNull((s.action as? SuggestionAction.ReviseForAway)?.laterRace?.message())

/**
 * The lines under a Realign card's diff: its [RealignProposal.notes], then, when it cannot be accepted, the checks it
 * fails by name, in the one wording a refused Accept uses too ([RevisionService.FAILS_CHECKS]), or that a workout it
 * changes cannot be written (SPEC AC 145, 146). What Apply writes is [applyRewritesText]'s.
 */
internal fun realignCardNotes(proposal: RealignProposal): List<String> =
    proposal.notes +
        when {
            proposal.acceptable -> emptyList()
            proposal.failingChecks.isNotEmpty() ->
                listOf(
                    "Accept is disabled: ${RevisionService.REALIGNED_FAILS} " +
                        "${proposal.failingChecks.joinToString("; ", transform = Rule::problemOf)}.",
                )
            proposal.realigned != null && !proposal.encodable -> listOf(UNWRITABLE)
            else -> emptyList()
        }

/** A Realign card's line when a workout it changes has no text Accept can write (SPEC AC 62, 63). */
internal const val UNWRITABLE = "Advisory only: a workout the realigned plan changes can't be written, so it cannot be accepted."

/** How the Realign card names [option] (SPEC AC 141). */
internal fun realignOptionLabel(option: RealignOption): String =
    when (option) {
        RealignOption.SHIFT_LATER -> "Shift later"
        RealignOption.REBUILD -> "Rebuild from this week"
    }
