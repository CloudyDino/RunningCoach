package com.runningcoach.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.runningcoach.domain.DAY_MONTH
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.ProposedChange
import com.runningcoach.domain.Rule
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.countOf
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.volume

/** The kind a Realign card is grouped under, and an Away card's. */
internal const val REALIGN_KIND = "Realign"
internal const val AWAY_KIND = "Away"
internal const val VOLUME_KIND = "Volume"

/** The kind every suggestion about a calendar workout that is not part of a plan is grouped under (DOMAIN "Calendar workouts"). */
internal const val CALENDAR_KIND = "Calendar workouts"

/** The kinds the triage list shows first, in this order; any other kind follows in the order it first appears. */
private val KIND_ORDER = listOf(REALIGN_KIND, AWAY_KIND, VOLUME_KIND)

/** One kind of actionable suggestion, as the triage list groups them: its [kind] and its [suggestions], in analysis order. */
internal data class SuggestionGroup(
    val kind: String,
    val suggestions: List<Suggestion>,
) {
    /** The group's heading: an Away group's names its periods. */
    val title: String get() = if (kind == AWAY_KIND) "Away periods" else kind
}

/**
 * An analysis's suggestions sorted for triage: the ones that can be accepted ([Suggestion.writable]) grouped by kind,
 * and the advisory rest, [information], which RunningCoach never writes. [toReview] counts only the first, as the
 * sidebar badge does.
 */
internal data class SuggestionTriage(
    val groups: List<SuggestionGroup>,
    val information: List<Suggestion>,
) {
    val toReview: Int get() = groups.sumOf { it.suggestions.size }
}

/** What the triage list shows: every actionable group, one kind of them, or the advisory suggestions. */
internal sealed interface TriageFilter {
    data object ToReview : TriageFilter

    data class Kind(
        val kind: String,
    ) : TriageFilter

    data object Information : TriageFilter
}

/**
 * The kind [s] is grouped under: a calendar workout's suggestion [CALENDAR_KIND], so it is never mistaken for a plan's; a
 * Realign or Away card's own; else its rule's category (SPEC AC 120).
 */
internal fun kindOf(s: Suggestion): String =
    when {
        s.calendarWorkout -> CALENDAR_KIND
        else -> planKindOf(s)
    }

private fun planKindOf(s: Suggestion): String =
    when (s.action) {
        is SuggestionAction.Realign -> REALIGN_KIND
        is SuggestionAction.ReviseForAway -> AWAY_KIND
        else -> categoryTag(s)
    }

/** [suggestions] sorted for triage ([SuggestionTriage]): Realign, Away and Volume first, then other kinds as they appear. */
internal fun triage(suggestions: List<Suggestion>): SuggestionTriage {
    val (actionable, advisory) = suggestions.partition { it.writable }
    val byKind = actionable.groupBy(::kindOf)
    val order = KIND_ORDER.filter { it in byKind } + byKind.keys.filterNot { it in KIND_ORDER }
    return SuggestionTriage(order.map { SuggestionGroup(it, byKind.getValue(it)) }, advisory)
}

/** How many of [suggestions] can be accepted: the sidebar badge and the page's count (SPEC AC 102). */
internal fun actionableCount(suggestions: List<Suggestion>): Int = suggestions.count { it.writable }

/** The groups [filter] shows of [triage]; none for [TriageFilter.Information], which shows the advisory ones instead. */
internal fun visibleGroups(
    triage: SuggestionTriage,
    filter: TriageFilter,
): List<SuggestionGroup> =
    when (filter) {
        TriageFilter.ToReview -> triage.groups
        is TriageFilter.Kind -> triage.groups.filter { it.kind == filter.kind }
        TriageFilter.Information -> emptyList()
    }

/** The "For information" group's one line: why RunningCoach writes none of the advisory suggestions. */
internal const val INFORMATION_EXTERNAL = "Changes RunningCoach won't write, because the plan was built outside the app"

/** The "For information" group's line when its suggestions are advisory for different reasons, each told on its card. */
internal const val INFORMATION_MIXED = "Changes RunningCoach won't write; open one to see where to make it instead"

/**
 * The "For information" group's one line for [advisory], each card's reason stated once instead of on every card: a plan
 * built outside the app ([fullyLabelled] false) says so; else the one notice they share, without its "Advisory only"
 * lead-in; else [INFORMATION_MIXED].
 */
internal fun informationReason(
    advisory: List<Suggestion>,
    fullyLabelled: Boolean,
): String {
    if (!fullyLabelled) return INFORMATION_EXTERNAL
    val notices = advisory.map(::advisoryNotice).distinct()
    return notices.singleOrNull()?.let(::withoutLeadIn) ?: INFORMATION_MIXED
}

/** Whether an advisory card opened in the "For information" group still says why: only when the group's line does not. */
internal fun cardSaysWhy(
    s: Suggestion,
    groupReason: String,
): Boolean = withoutLeadIn(advisoryNotice(s)) != groupReason

/** [notice] without its "Advisory only: " lead-in and closing full stop, as the group's line states it. */
private fun withoutLeadIn(notice: String): String =
    notice
        .removePrefix("Advisory only: ")
        .removeSuffix(".")
        .replaceFirstChar { it.uppercase() }

/**
 * Several volume trims shown as one row: [suggestions] trim [runs] in [weeks] Mon–Sun weeks by [cut] in [unit] all
 * told (null when a workout's volume before cannot be read), every one an easy run when [easyOnly].
 */
internal data class TrimBatch(
    val suggestions: List<Suggestion>,
    val weeks: Int,
    val cut: Double?,
    val unit: VolumeUnit?,
    val easyOnly: Boolean,
) {
    val runs: Int get() = suggestions.size
}

/** The trims of [group] that collapse into one row, a volume group's workout edits that trim a run; null for fewer than two. */
internal fun trimBatch(group: SuggestionGroup): TrimBatch? {
    if (group.kind != VOLUME_KIND) return null
    val trims = group.suggestions.filter { it.change == ProposedChange.TRIM && it.action == SuggestionAction.WorkoutEdit }
    if (trims.size < 2) return null
    val cuts = trims.map { s -> s.afterVolume?.let { after -> volumeBefore(s)?.let { it - after } } }
    val weeks = trims.mapNotNull { it.targetDate?.let(::mondayOnOrBefore) }.distinct().size
    return TrimBatch(
        suggestions = trims,
        weeks = weeks,
        cut = if (cuts.any { it == null }) null else cuts.sumOf { it ?: 0.0 },
        unit = trims.map { it.volumeUnit }.distinct().singleOrNull(),
        easyOnly = trims.all { it.targetKind == WorkoutKind.EASY },
    )
}

/**
 * The running volume of [s]'s workout before the edit, outside repeat blocks, as its [Suggestion.afterVolume] counts it
 * after: in the plan's measure, so an external or pre-QA-24 plan's walks count on both sides (COR-1); null without the
 * workout's steps or the plan's unit.
 */
private fun volumeBefore(s: Suggestion): Double? {
    val unit = s.volumeUnit ?: return null
    val steps = s.before?.steps ?: return null
    return steps.filterIsInstance<LeafStep>().sumOf { it.volume(unit, s.walksCounted) }
}

/** The batch row's title in [units], as in "Trim 9 easy runs across 4 weeks (−14.6 mi)". */
internal fun trimBatchTitle(
    batch: TrimBatch,
    units: Units,
): String {
    val runs = if (batch.easyOnly) "easy runs" else "runs"
    val weeks = countOf(batch.weeks, "week")
    val cut = batch.cut?.let { c -> batch.unit?.let { " (−${units.volume(it, c)})" } }.orEmpty()
    return "Trim ${batch.runs} $runs across $weeks$cut"
}

/** Why a batch of trims has no "Accept all": accepting one changes the week, so the others are worked out again. */
internal const val TRIM_BATCH_NOTE =
    "Accept each on its own: accepting one changes its week, so RunningCoach works the others out again."

/**
 * The line under the batch row's title: the volume problem the trims address, by the drafts' specific limits, with the
 * weekly limits named once ("Weekly volume above the ceiling and the safe build rate") rather than once per week.
 */
internal fun trimBatchProblem(suggestions: List<Suggestion>): String {
    val problems = suggestions.mapNotNull { it.problem }.distinct()
    if (problems.isEmpty()) return Rule.R1.violation.orEmpty()
    val weekly = problems.filter { it.startsWith(WEEKLY_VOLUME_ABOVE) }
    val limits = listOf(CEILING, SAFE_BUILD_RATE).filter { limit -> weekly.any { it.contains(limit) } }
    val merged = limits.takeIf { it.isNotEmpty() }?.let { "$WEEKLY_VOLUME_ABOVE ${it.joinToString(" and ")}" }
    return (listOfNotNull(merged) + (problems - weekly.toSet())).joinToString("; ")
}

private const val WEEKLY_VOLUME_ABOVE = "Weekly volume above"
private const val CEILING = "the ceiling"
private const val SAFE_BUILD_RATE = "the safe build rate"

/** [s]'s date tag on its row: an Away card's stretch ("12–15 Dec"), else its workout's date, else none. */
internal fun rowTag(s: Suggestion): String? {
    (s.action as? SuggestionAction.ReviseForAway)?.stretch?.let { (first, last) ->
        return if (first.month ==
            last.month
        ) {
            "${first.dayOfMonth}–${last.format(DAY_MONTH)}"
        } else {
            "${first.format(DAY_MONTH)} – ${last.format(DAY_MONTH)}"
        }
    }
    return s.targetDate?.format(Dates.weekdayDayMonth)
}

/**
 * [s]'s row title: an Away card says what it does to the plan, as in "Remove 3 workouts, ease the 2 after", from its
 * diff; any other card its plain title ([cardTitle]).
 */
internal fun rowTitle(
    s: Suggestion,
    units: Units,
): String {
    if (s.action !is SuggestionAction.ReviseForAway || s.planDiff.isEmpty()) return cardTitle(s, units)
    val removed = s.planDiff.count { it.proposed == null }
    val eased = s.planDiff.size - removed
    val parts =
        listOfNotNull(
            removed.takeIf { it > 0 }?.let { "remove ${countOf(it, "workout")}" },
            eased.takeIf { it > 0 }?.let {
                if (removed >
                    0
                ) {
                    "ease the $it after"
                } else {
                    "ease ${countOf(it, "workout")}"
                }
            },
        )
    return parts.joinToString(", ").replaceFirstChar { it.uppercase() }
}

/** [name]'s calendar, or the athlete's when no name is known: "Alex Rivera's calendar". */
internal fun calendarOf(name: String?): String = "${name?.takeIf { it.isNotBlank() } ?: "the athlete"}'s calendar"

/** The write rule, stated once under the Suggestions header and naming the athlete [name]. */
internal fun writeRuleText(name: String?): String =
    "Accepting writes to ${calendarOf(name)} in intervals.icu. You'll see exactly what is added and removed before anything is written."

/** The one method question, for the plan named [planName]. */
internal fun methodQuestion(planName: String?): String =
    "Which method built ${planName ?: "this plan"}? RunningCoach needs it to apply its changes."

/**
 * The rows J and K move through, in the order the list shows them: each [shown] group's, a batch of trims' own rows first
 * while it is open ([openBatches], by kind), then the [information] rows while that group is listed ([informationShown]).
 */
internal fun triageRowOrder(
    shown: List<SuggestionGroup>,
    openBatches: Set<String>,
    information: List<Suggestion>,
    informationShown: Boolean,
): List<Suggestion> =
    shown.flatMap { group ->
        val batch = trimBatch(group)
        val trims = batch?.suggestions?.takeIf { group.kind in openBatches }.orEmpty()
        trims + group.suggestions.filterNot { batch != null && it in batch.suggestions }
    } + information.takeIf { informationShown }.orEmpty()

/** The line the list shows once [filter] has no card left, and it went back to To review. */
internal fun emptiedNote(filter: TriageFilter): String {
    val name =
        when (filter) {
            is TriageFilter.Kind -> filter.kind
            TriageFilter.Information -> "For information"
            TriageFilter.ToReview -> "To review"
        }
    return "Nothing left under $name; showing everything to review."
}

/**
 * The triage list's own state (DESIGN "Suggestions"), kept out of the composable so it is tested as is: the [filter], the
 * rows [opened] to their cards, the trim batches open by kind ([openBatches]), the row J and K [focused], and the [note]
 * saying the filter went back to To review. Only [onKey]'s Reject reaches the holder; A only opens a card.
 */
internal class TriageListState {
    var filter: TriageFilter by mutableStateOf(TriageFilter.ToReview)
        private set
    var opened: Set<String> by mutableStateOf(emptySet())
        private set
    var openBatches: Set<String> by mutableStateOf(emptySet())
        private set
    var focused: String? by mutableStateOf(null)
        private set
    var note: String? by mutableStateOf(null)
        private set

    /** Shows [next], as its pill does. */
    fun select(next: TriageFilter) {
        filter = next
        note = null
    }

    /** Opens [s]'s card, or closes it. */
    fun toggle(s: Suggestion) {
        opened = if (s.fingerprint in opened) opened - s.fingerprint else opened + s.fingerprint
    }

    /** Opens the trim batch of [kind], or closes it. */
    fun toggleBatch(kind: String) {
        openBatches = if (kind in openBatches) openBatches - kind else openBatches + kind
    }

    /** An Away card's Realign action: the list shows To review, where the Realign card sits, unless it shows Realign. */
    fun showRealign() {
        if (filter != TriageFilter.Kind(REALIGN_KIND)) select(TriageFilter.ToReview)
    }

    /** Goes back to To review, with [note], once the [filter] is none of the [available] ones: its last card is gone. */
    fun follow(available: Set<TriageFilter>) {
        val gone = filter.takeIf { it != TriageFilter.ToReview && it !in available } ?: return
        filter = TriageFilter.ToReview
        note = emptiedNote(gone)
    }

    /**
     * J, K, A and R on the rows in [order]: J and K move the focus, A opens the focused row's card and never writes, and
     * R [reject]s the focused row, the focus moving to the row after it. False for any other shortcut.
     */
    fun onKey(
        shortcut: Shortcut,
        order: List<Suggestion>,
        reject: (Suggestion) -> Unit,
    ): Boolean {
        val ids = order.map { it.fingerprint }
        when (shortcut) {
            Shortcut.NextRow -> focused = stepRow(ids, focused, 1)
            Shortcut.PreviousRow -> focused = stepRow(ids, focused, -1)
            Shortcut.ReviewRow -> focused?.takeIf { it in ids }?.let { opened = opened + it }
            Shortcut.RejectRow ->
                order.firstOrNull { it.fingerprint == focused }?.let { target ->
                    focused = rowAfterRemoving(ids, target.fingerprint)
                    reject(target)
                }
            else -> return false
        }
        return true
    }
}
