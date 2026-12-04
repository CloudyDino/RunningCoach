package com.runningcoach.ui

import com.runningcoach.app.RevisionService
import com.runningcoach.app.shortReason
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
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.formatOneDecimal
import java.time.format.TextStyle

/** What the threshold confirmation must say about what changes and what does not (SPEC AC 88). */
internal const val THRESHOLD_CONFIRM_TEXT =
    "Workouts carry explicit pace ranges and will not change. Zone colouring of past runs will change."

/** What accepting an Away or Realign card deletes from intervals.icu: the replaced plan's planned workouts from today on. */
internal const val OLD_WORKOUTS_DELETED = "The current plan's planned workouts from today on are deleted from intervals.icu."

/** What a write that would change today does once the athlete has run today (REQUEST 14). */
internal const val TODAY_KEPT_AFTER_RUN = "If you've already run today, today's workout stays and the change starts tomorrow."

/** The card's main button: Accept, or none for an advisory. */
internal enum class CardButton { ACCEPT, NONE }

/** The main button for [s], decided by its action alone. */
internal fun cardButton(s: Suggestion): CardButton =
    when (s.action) {
        null -> CardButton.NONE
        SuggestionAction.WorkoutEdit, is SuggestionAction.StoreGoal, is SuggestionAction.WriteThreshold,
        is SuggestionAction.ReviseForAway, is SuggestionAction.Realign,
        -> CardButton.ACCEPT
    }

/**
 * [s]'s plain-language title, on its card and in the dashboard preview, with volumes in the user's display [units]
 * (SPEC AC 117): the verb of the change it proposes, the target's weekday and kind, and the key change, as in "Trim
 * Tuesday's easy run to 3.4 mi". A threshold card states the pace change, an Away card its stretch ("Away 10 Mar – 16
 * Mar", SPEC AC 62); a suggestion with no proposed workout states its value change, else the reason's first sentence.
 */
internal fun cardTitle(
    s: Suggestion,
    units: Units,
): String {
    s.threshold?.let { return "Run threshold pace ${pace(it.settingSecPerMi, units)} → ${units.pace(it.tPaceSecPerMi)}" }
    (s.action as? SuggestionAction.ReviseForAway)?.stretch?.let { (first, last) ->
        return "Away ${first.format(DAY_MONTH)} – ${last.format(DAY_MONTH)}"
    }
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
 * the earliest race date (SPEC AC 77), then, when it can be accepted, what accepting writes and what it deletes from
 * intervals.icu (SPEC AC 69).
 */
internal fun awayCardNotes(s: Suggestion): List<String> =
    s.notes +
        listOfNotNull(
            (s.action as? SuggestionAction.ReviseForAway)?.laterRace?.message(),
            acceptWrites("a revised copy of this plan").takeIf { s.writable },
        )

/** What accepting a card that writes [plan] does, and what it deletes from intervals.icu (SPEC AC 69, 146). */
private fun acceptWrites(plan: String) =
    "Accepting writes $plan from today on and applies it in place of the current one. $OLD_WORKOUTS_DELETED $TODAY_KEPT_AFTER_RUN"

/** What applying the [kind] plan does to the applied one, in its replace prompt (SPEC AC 69, 146). */
private fun replaces(kind: String) = "The $kind plan is applied in its place."

/** What applying a revised plan does to the applied one, in its replace prompt (SPEC AC 69). */
internal val REVISION_REPLACES = replaces("revised")

/** What applying a realigned plan does to the applied one, in its replace prompt (SPEC AC 146). */
internal val REALIGN_REPLACES = replaces("realigned")

/**
 * The lines under a Realign card's diff: its [RealignProposal.notes], then, when it can be accepted, what accepting
 * writes and what it deletes from intervals.icu; else the checks it fails by name, in the one wording a refused Accept
 * uses too ([RevisionService.FAILS_CHECKS]), or that a workout it changes cannot be written (SPEC AC 145, 146).
 */
internal fun realignCardNotes(proposal: RealignProposal): List<String> =
    proposal.notes +
        when {
            proposal.acceptable -> listOf(acceptWrites("the realigned plan"))
            proposal.failingChecks.isNotEmpty() ->
                listOf("Accept is disabled: ${RevisionService.REALIGNED_FAILS} ${proposal.failingChecks.joinToString("; ")}.")
            (proposal.plan != null || proposal.shifted != null) && !proposal.encodable -> listOf(UNWRITABLE)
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
