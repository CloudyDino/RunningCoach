package com.runningcoach.domain

import java.security.MessageDigest
import java.time.LocalDate
import java.util.HexFormat

/**
 * Rule ids a suggestion carries: `R/AGENTS.md` §6 rules 0–8, the injury-confirm advisory, the threshold advisory,
 * the Away and Limited cards on time away and limited days (SPEC AC 61, 80), the Realign card (AC 133), and the calendar
 * workout checks of back-to-back hard days and of paces for current fitness (DOMAIN "Calendar workouts").
 */
object RuleIds {
    fun rule(n: Int): String = "§6 rule $n"

    const val INJURY_CONFIRM = "§6 rule 8 confirm"
    const val THRESHOLD = "threshold"
    const val AWAY = "away"
    const val LIMITED = "limited"
    const val REALIGN = "realign"
    const val HARD_DAYS = "hard days"
    const val PACE = "pace"
}

/** Wellness `injury` at or above this, on intervals.icu's 1–4 scale, counts as a niggle worth reporting. */
const val INJURY_NIGGLE_THRESHOLD = 2.0

/**
 * An injury the athlete reported in the app, or a SICK or INJURED span of their calendar when [fromCalendar]; it stays
 * active until [resolvedOn] is set (AC 68).
 */
data class InjuryReport(
    val startDate: LocalDate,
    val note: String,
    val resolvedOn: LocalDate?,
    val fromCalendar: Boolean = false,
) {
    val active: Boolean get() = resolvedOn == null
}

/** A plan workout the athlete has completed on [date]. */
data class CompletedWorkout(
    val workoutId: Long,
    val date: LocalDate,
)

/**
 * The plan's goal, [goalSec], from before the layoff of [layoffStart] through [layoffLast] moved it. Rule 0 moves the
 * goal from this one for any layoff overlapping those days, so neither accepting its card again nor a layoff whose
 * first or last day shifts (a run arriving late, a span added) ever moves the goal twice for the same days.
 */
data class GoalBeforeLayoff(
    val layoffStart: LocalDate,
    val goalSec: Int,
    val layoffLast: LocalDate = layoffStart,
) {
    /** Whether the layoff this goal was moved for shares a day with [first] through [last]. */
    fun overlaps(
        first: LocalDate,
        last: LocalDate,
    ): Boolean = layoffStart <= last && layoffLast >= first
}

/** What accepting a rule 0 goal card stores in the plan's record: the goal [goalSec], moved from [from]. */
data class GoalUpdate(
    val goalSec: Int,
    val from: GoalBeforeLayoff,
)

/**
 * What the threshold card rests on: the anchor [anchorName] on [anchorDate] over [distanceM] in [timeSec], both
 * normalised, its [vdot] and that VDOT's T pace [tPaceSecPerMi]; the analysed plan's own T band [planTPace] and the
 * athlete's Run threshold setting [settingSecPerMi], each null when there is none. Display only: what accepting
 * the card writes is its [SuggestionAction.WriteThreshold].
 */
data class ThresholdBasis(
    val anchorName: String,
    val anchorDate: LocalDate,
    val distanceM: Double,
    val timeSec: Int,
    val vdot: Double,
    val tPaceSecPerMi: Double,
    val planTPace: PaceBand?,
    val settingSecPerMi: Double?,
)

/**
 * One row of an Away card's plan diff (SPEC AC 62): the workout's date as [label], its title [now] and the title it
 * becomes, [proposed]; null when it is removed.
 */
data class PlanDiffLine(
    val label: String,
    val now: String,
    val proposed: String?,
)

/** What a revised plan does to its workout [workoutId] (SPEC AC 63–67). */
sealed interface RevisionOp {
    val workoutId: Long

    /** Drops the workout. */
    data class Remove(
        override val workoutId: Long,
    ) : RevisionOp

    /** Keeps the workout's date with [name] and the workout text [description] in its place. */
    data class Replace(
        override val workoutId: Long,
        val name: String,
        val description: String,
    ) : RevisionOp
}

/**
 * What accepting a suggestion does; a suggestion without one is advisory. Only a [WorkoutEdit] depends on the edit
 * encoding and the plan's labels to be writable (`RulesEngine`).
 */
sealed interface SuggestionAction {
    /** Writes the suggestion's after text to its target workout in intervals.icu (`AcceptService`). */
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
    ) : SuggestionAction

    /**
     * Revises the analysed plan around the away [stretch] it was not built around: its workouts from today, or from
     * tomorrow once today's run is done ([AnalysisInput.firstChangeableDay]), with [ops]
     * applied, and [goal], when set, as the moved goal (SPEC AC 61–68, 214). On a Race plan whose stretch's return window
     * runs into its peak or taper, the card carries the [laterRace] note, and [realignOffered] when the plan can be
     * realigned instead (an applied plan built here, AC 77, 133).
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

    /**
     * Writes the suggestion's after text to its target, a calendar workout that is not part of a plan, in that calendar
     * event alone: no plan folder or workout is created or changed (`AcceptService.acceptCalendar`).
     */
    data object CalendarEdit : SuggestionAction

    /**
     * Writes each writable workout of the suggestion's [Suggestion.weekEdits] to its after text in one Accept: a rule 1
     * card that brings an over-limit week to its limit. A plan's are edited in place, each workout with its one calendar
     * event (`AcceptService.acceptWeek`); a calendar schedule's in their own calendar events alone
     * (`AcceptService.acceptCalendarWeek`). One that fails restores those already written.
     */
    data object TrimWeek : SuggestionAction
}

/**
 * One workout a [SuggestionAction.TrimWeek] card changes: workout or calendar event [workoutId] of [kind] on [date], from
 * [before] to [after], [cut] shorter in the plan method's unit ([volumeUnit]), [volumeAfter] long once edited; [shownCut]
 * is the cut as its card's row shows it, its before less its after each rounded as shown. It is written only when
 * [writable]: its edit can be written exactly; otherwise the card shows it for the athlete to make.
 */
data class WeekEdit(
    val workoutId: Long,
    val date: LocalDate,
    val kind: WorkoutKind,
    val before: WorkoutSnapshot,
    val after: WorkoutSnapshot,
    val cut: Double,
    val volumeAfter: Double,
    val volumeUnit: VolumeUnit,
    val writable: Boolean,
    val shownCut: Double = cut,
)

/**
 * Everything one analysis reads. [plan] is null when no plan folder is analysed; [methodKnown] is false when the plan's
 * method was neither recorded nor chosen; [volumeCeiling] is the effective ceiling (`Analytics.effectiveCeiling`) in
 * the plan method's unit, as are [athleteBasis] and [planBasis]; [activities] cover [activitiesFrom] through [today];
 * [thresholdPaceSetting] is the athlete's Run threshold pace in sec/mi.
 */
data class AnalysisInput(
    val today: LocalDate,
    val plan: AnalysedPlan?,
    val methodKnown: Boolean,
    val runsPerWeek: Int,
    val volumeCeiling: Double?,
    val activities: List<RunActivity>,
    val activitiesFrom: LocalDate,
    val wellness: List<WellnessRecord>,
    val injuryReports: List<InjuryReport>,
    val anchorVdot: Double?,
    val thresholdPaceSetting: Double?,
    val raceDate: LocalDate?,
    val completedWorkouts: List<CompletedWorkout>,
    val rejectedFingerprints: Set<String>,
    /** False for a plan built outside the app (`WorkoutClassifier.isFullyLabelled`); every edit to it is then advisory. */
    val fullyLabelled: Boolean = true,
    /** SICK, INJURED and HOLIDAY spans overlapping [activitiesFrom] onwards, and the athlete's away periods. */
    val calendarSpans: List<CalendarSpan> = emptyList(),
    /** The athlete's progression basis as of [today] (`Analytics.volumeBasis`). */
    val athleteBasis: ProgressionBasis = ProgressionBasis(),
    /**
     * The basis a generated [plan] was built from, as its record stores it; null for an external plan or a record
     * written before bases were stored, which rule 1 judges by [athleteBasis] instead.
     */
    val planBasis: ProgressionBasis? = null,
    /** The analysed plan's goal time in seconds, as its record stores it; null when none is set. */
    val goalTimeSec: Int? = null,
    /** The goal before the layoff that last moved [goalTimeSec]; null when no layoff card was accepted since it was set. */
    val goalBeforeLayoff: GoalBeforeLayoff? = null,
    /** The current fitness anchor [anchorVdot] comes from, and its activity's name; null without one. */
    val anchor: AnchorCandidate? = null,
    val anchorName: String? = null,
    /** The id of the athlete's first sport-settings record covering `Run`, the one the threshold card writes. */
    val thresholdSettingsId: Long? = null,
    /**
     * What [plan] meant its weeks to be (SPEC AC 178–184); [PlanIntent.NONE] when unknown (an external plan, a legacy
     * record), a Race plan with nothing judged as intended.
     */
    val planIntent: PlanIntent = PlanIntent.NONE,
    /** Whether a revision of [plan] can be written, and if not why (SPEC AC 61, 75). */
    val revisable: Revisable = Revisable.NOT_BUILT_HERE,
    /** What [plan]'s record says it was built from, set only when it can be realigned (SPEC AC 133); else null. */
    val realignInput: RealignInput? = null,
    /** The deviations [plan]'s record stores as accepted for its moved workouts (move SPEC AC 110). */
    val acceptedDeviations: List<AcceptedDeviation> = emptyList(),
    /**
     * Whether rule 1 leaves out each down week of [planIntent] and the week after it, as it does for the generator's own
     * shape; false when it judges a user's move, which a down week does not excuse (QA-4).
     */
    val downWeeksExempt: Boolean = true,
    /**
     * The workouts of [plan] the rules count but never edit: on a calendar schedule (`CalendarSchedule`), every workout
     * but the loose calendar ones, such as the applied plan's beside them.
     */
    val fixedWorkoutIds: Set<Long> = emptySet(),
    /**
     * The week indexes of [plan] whose volume and long-run share are judged; null for every week. A calendar schedule
     * judges only the weeks its list wholly covers with every workout read (`CalendarSchedule.wholeWeeks`).
     */
    val judgedWeeks: Set<Int>? = null,
    /**
     * By Monday, the volume the applied plan's own rule 1 holds each of its weeks to (`RulesEngine.planWeekLimits`): loose
     * calendar workouts beside it are held to these instead of the athlete's history.
     */
    val planWeekLimits: Map<LocalDate, Double> = emptyMap(),
    /**
     * Whether rule 1's per-run walk counts a run over the limit as cut to it: on a calendar schedule, whose over-long runs
     * the rules shorten, so later weeks step up from the shortened runs.
     */
    val chainsPerRun: Boolean = false,
    /** Races of the athlete's calendar by date (RACE_A/B/C events): hard days the hard-day check spaces workouts from. */
    val raceDays: Map<LocalDate, String> = emptyMap(),
) {
    /** Whether rule 1's weekly volume and rule 2's long-run share judge week [i] of [plan] ([judgedWeeks]). */
    fun judgesWeek(i: Int): Boolean = judgedWeeks?.contains(i) ?: true

    /**
     * The first day an Away or Realign card's plan changes: today, or tomorrow once [activities] hold today's run
     * ([PlanRevision.firstChangeableDay], REQUEST 14).
     */
    val firstChangeableDay: LocalDate get() = PlanRevision.firstChangeableDay(today, activities)
}

/**
 * Whether an Away card's revision of the analysed plan can be written, else why not ([reason], which its advisory card
 * states): a revision is written only for the athlete's applied plan, built here (its record's origin GENERATED), whose
 * record names that athlete and the owner (SPEC AC 61, 75).
 */
enum class Revisable(
    val reason: String?,
) {
    YES(null),
    NOT_BUILT_HERE("the plan was not built in RunningCoach, so RunningCoach does not revise it"),
    NOT_APPLIED("this plan is not the athlete's applied plan, so RunningCoach does not revise it; analyse the applied plan"),
    OTHER_ATHLETE("this plan was built for another athlete, so RunningCoach does not revise it for this one"),
}

/**
 * A workout as a suggestion shows it: its title, its steps (null when unparsed) and its workout text. [shown] is the
 * title and text as the diff compares them, rendered as the other pane is so the two differ only where the workout
 * does (`RulesEngine`); display only, never written or compared.
 */
data class WorkoutSnapshot(
    val name: String,
    val steps: List<StepNode>?,
    val text: String,
    val shown: String = "$name\n$text",
)

enum class Change { SAME, ADDED, REMOVED }

/**
 * Stands in for a step the encoder cannot write, in a previewed after text that has no original line for it; a diff
 * never shows it ([diffLines]).
 */
const val INCOMPLETE_STEP = "(step without amount or pace)"

/** The encoder's default intensity token, which says nothing a reader needs; a diff never shows it ([diffLines]). */
private val ACTIVE_INTENSITY = Regex("""\s*intensity=active\b""")
private val INCOMPLETE_STEP_MARK = Regex("""\s*""" + Regex.escape(INCOMPLETE_STEP))

/**
 * One line of a before/after diff; a [Change.SAME] line is unchanged in both panes. A changed line's [spans] are the
 * character ranges that differ from the line it replaces, or the whole line when it replaces none.
 */
data class DiffLine(
    val text: String,
    val change: Change,
    val spans: List<IntRange> = emptyList(),
)

/**
 * Line diff of [before] against [after] along their longest common subsequence; removals precede additions at a change.
 * Encoder noise ([ACTIVE_INTENSITY], [INCOMPLETE_STEP]) is stripped first (SPEC AC 119). Within a change the k-th removed
 * line pairs with the k-th added one, and each highlights only what lies between their common prefix and suffix (SPEC
 * AC 118).
 */
fun diffLines(
    before: String,
    after: String,
): List<DiffLine> {
    val a = before.lines().map(::withoutNoise)
    val b = after.lines().map(::withoutNoise)
    // common[i][j]: longest common subsequence of a[i..] and b[j..].
    val common = Array(a.size + 1) { IntArray(b.size + 1) }
    for (i in a.indices.reversed()) {
        for (j in b.indices.reversed()) {
            common[i][j] = if (a[i] == b[j]) common[i + 1][j + 1] + 1 else maxOf(common[i + 1][j], common[i][j + 1])
        }
    }
    val diff = mutableListOf<DiffLine>()
    var i = 0
    var j = 0
    while (i < a.size || j < b.size) {
        when {
            i < a.size && j < b.size && a[i] == b[j] -> {
                diff += DiffLine(a[i], Change.SAME)
                i++
                j++
            }
            j == b.size || (i < a.size && common[i + 1][j] >= common[i][j + 1]) -> diff += DiffLine(a[i++], Change.REMOVED)
            else -> diff += DiffLine(b[j++], Change.ADDED)
        }
    }
    return withSpans(diff)
}

/** [line] without the encoder's default intensity token and the incomplete-step marker. */
private fun withoutNoise(line: String): String = line.replace(ACTIVE_INTENSITY, "").replace(INCOMPLETE_STEP_MARK, "")

/** [diff] with each changed line's [DiffLine.spans]: paired lines by common prefix and suffix, unpaired ones whole. */
private fun withSpans(diff: List<DiffLine>): List<DiffLine> {
    val out = mutableListOf<DiffLine>()
    var k = 0
    while (k < diff.size) {
        if (diff[k].change == Change.SAME) {
            out += diff[k++]
            continue
        }
        val removed = diff.drop(k).takeWhile { it.change == Change.REMOVED }
        val added = diff.drop(k + removed.size).takeWhile { it.change == Change.ADDED }
        val pairs = minOf(removed.size, added.size)
        val spans = removed.zip(added).map { (r, a) -> changedSpans(r.text, a.text) }
        out += removed.mapIndexed { n, r -> r.copy(spans = if (n < pairs) spans[n].first else whole(r.text)) }
        out += added.mapIndexed { n, a -> a.copy(spans = if (n < pairs) spans[n].second else whole(a.text)) }
        k += removed.size + added.size
    }
    return out
}

/** The range of [old] and of [new] between their common prefix and suffix; empty for a side with nothing there. */
private fun changedSpans(
    old: String,
    new: String,
): Pair<List<IntRange>, List<IntRange>> {
    val prefix = old.commonPrefixWith(new).length
    val suffix = old.drop(prefix).commonSuffixWith(new.drop(prefix)).length
    return nonEmpty(prefix until old.length - suffix) to nonEmpty(prefix until new.length - suffix)
}

private fun whole(text: String): List<IntRange> = nonEmpty(text.indices)

private fun nonEmpty(range: IntRange): List<IntRange> = if (range.isEmpty()) emptyList() else listOf(range)

/**
 * One coaching suggestion. A targeted suggestion names [targetWorkoutId] and shows [before]/[after]; an untargeted one
 * states [currentValue]/[proposedValue]. [action] is what accepting it does, null when there is nothing to accept, and
 * only a [writable] suggestion can be accepted (a workout edit that cannot be written is advisory). Suggestions sharing
 * a [groupId] come from one rule action spanning several workouts. [threshold] is what a threshold card rests on, shown
 * on the card. [targetKind] is the target's classified kind, null without a target. With a proposed workout,
 * [afterVolume] is its running outside repeat blocks, the figure its derived title leads with, in [volumeUnit], the
 * analysed plan method's, measured as the plan's own rules measure it, walks counted when [walksCounted] (COR-1); [change]
 * is the edit it makes. All three are null without one. [problem] is the specific limit the suggestion breaks, when its
 * rule has one. [planDiff] lists each workout
 * a plan revision changes and [notes] what else the card says, such as its goal line (SPEC AC 62, 214).
 * [advisoryReason] says why an advisory card cannot be accepted when the rule's usual notice does not (an Away card on a
 * plan RunningCoach does not revise, SPEC AC 61, 75). [calendarWorkout] marks a suggestion about the athlete's calendar
 * workouts that are not part of a plan, whose target is a calendar event (DOMAIN "Calendar workouts"). [title] is the
 * card's own title, when it has one, and [weekEdits] the workouts a [SuggestionAction.TrimWeek] card changes.
 */
data class Suggestion(
    val ruleId: String,
    val reason: String,
    val citation: String,
    val targetWorkoutId: Long?,
    val targetDate: LocalDate?,
    val groupId: String?,
    val writable: Boolean,
    val before: WorkoutSnapshot?,
    val after: WorkoutSnapshot?,
    val currentValue: String?,
    val proposedValue: String?,
    val fingerprint: String,
    val action: SuggestionAction? = null,
    val threshold: ThresholdBasis? = null,
    val targetKind: WorkoutKind? = null,
    val afterVolume: Double? = null,
    val volumeUnit: VolumeUnit? = null,
    val change: ProposedChange? = null,
    val planDiff: List<PlanDiffLine> = emptyList(),
    val notes: List<String> = emptyList(),
    val advisoryReason: String? = null,
    val walksCounted: Boolean = false,
    val problem: String? = null,
    val calendarWorkout: Boolean = false,
    val title: String? = null,
    val weekEdits: List<WeekEdit> = emptyList(),
    /**
     * The workout and day the finding is about: its target's, or for an advisory with none its subject's, which
     * [targetWorkoutId] and [targetDate] leave out. A move or deletion of a calendar workout compares findings by them
     * (`LooseEdits.newFindings`).
     */
    val subjectWorkoutId: Long? = null,
    val subjectDate: LocalDate? = null,
    /** What a check that quotes this finding says of it, when its [reason] also describes its changes: rule 1's week card. */
    val findingText: String? = null,
) {
    /** Line diff of title plus workout text as shown ([WorkoutSnapshot.shown]), before against after; empty without both (AC 64). */
    fun diff(): List<DiffLine> {
        val from = before ?: return emptyList()
        val to = after ?: return emptyList()
        return diffLines(from.shown, to.shown)
    }
}

/**
 * A suggestion's identity across analyses: rule, target and a SHA-256 of the proposed workout text and the values the
 * rule compared. It never includes the analysis date, so a rejection holds until the inputs change (AC 65, 66).
 */
fun fingerprint(
    ruleId: String,
    workoutId: Long?,
    encodedText: String,
    comparedValues: List<String>,
): String = "$ruleId|${workoutId ?: "-"}|" + sha256Hex(encodedText + "\n" + comparedValues.joinToString("|"))

/** [text]'s SHA-256 as lowercase hex: a suggestion's fingerprint, and a move preview's (`MoveService`). */
internal fun sha256Hex(text: String): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))
