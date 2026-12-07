package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.ClassifiedWorkout
import com.runningcoach.domain.DAYS_PER_WEEK
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.Rule
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.ThresholdBasis
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.VolumeMath.VOLUME_EPSILON
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.Zone
import com.runningcoach.domain.ZonePoint
import com.runningcoach.domain.countOf
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.formatPace
import com.runningcoach.domain.formatShortDate
import com.runningcoach.domain.hasLabel
import com.runningcoach.domain.label
import com.runningcoach.domain.weekIndexFrom
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlin.math.abs
import kotlin.math.roundToInt

/** `R/AGENTS.md` §6 rules 3 (per-session caps), 4 (no I work before the taper), 6 (quality days) and the threshold check. */
internal object QualityRules {
    // Weeks before race week in which rule 4 allows no I work.
    private const val NO_INTERVAL_WEEKS = 3

    // Above this many rep-count combinations, rule 3 stops trying them all and cuts block by block instead.
    private const val MAX_REP_COMBINATIONS = 1024L

    // Compared value of a rule 4 advisory given for want of a labelled T pace.
    private const val NO_T_PACE = "no T pace"

    // A threshold setting within this many sec/mi of the anchor's T pace is close enough to leave alone.
    private const val THRESHOLD_TOLERANCE_SEC_PER_MI = 1.0

    // Anchors recorded as activities, the only ones that may change the athlete's threshold setting.
    private val WRITABLE_ANCHOR_SOURCES = setOf(AnchorSource.RACE, AnchorSource.HARD_EFFORT)

    private const val PHASE_CITATION =
        "Daniels' Running Formula ch. 13 (R, then I mid-block, then T and race pace last; no VO2max peak right before the taper)"
    private const val THRESHOLD_CITATION = "Daniels' Running Formula ch. 5 (threshold pace read from the VDOT tables)"

    /**
     * Rule 3: a session from today over a per-session zone cap of its week's distance (AC 50-53; caps are per session,
     * so two compliant sessions never add up, AC 51) or over the threshold-time cap (AC 54) keeps its repeats but at
     * the most reps that comply, at least one. Races are exempt (AC 55).
     */
    fun rule3(input: AnalysisInput): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        val method = plan.method
        return plan.workouts
            .filter { it.kind != WorkoutKind.RACE && it.date >= input.today.toKotlinLocalDate() && it.workout.doc != null }
            .mapNotNull { session ->
                val weekDistance = weekDistance(plan, session.weekIndex)
                val zonesOver = zonesOverCap(method, session, weekDistance)
                val timeOver = overThresholdTime(method, session)
                if (zonesOver.isEmpty() && !timeOver) return@mapNotNull null
                val problems =
                    zonesOver.map { zone ->
                        "zone $zone work is ${percentageAboveLimit(
                            zoneDistance(session, zone) / weekDistance,
                            method.sessionZoneCaps.getValue(zone),
                        )}% of the week's distance, " +
                            "above the ${wholePercent(method.sessionZoneCaps.getValue(zone))}% per-session cap"
                    } +
                        listOfNotNull(
                            if (timeOver) {
                                "${minutes(session.zoneTimeSec.getValue(method.thresholdZone))} min at zone ${method.thresholdZone} pace " +
                                    "is above the ${minutes(method.thresholdMaxSecPerSession.toDouble())} min per-session cap"
                            } else {
                                null
                            },
                        )
                val overZones = zonesOver + listOfNotNull(method.thresholdZone.takeIf { timeOver })
                val afterSteps = fewerReps(plan, session, weekDistance, overZones)
                if (afterSteps == null) {
                    // No rep count fits the caps, so there is no edit to offer: say what to change instead.
                    val caps =
                        zonesOver.map { "zone $it at most ${wholePercent(method.sessionZoneCaps.getValue(it))}% of the week" } +
                            listOfNotNull(
                                if (timeOver) {
                                    "at most ${minutes(
                                        method.thresholdMaxSecPerSession.toDouble(),
                                    )} min at zone ${method.thresholdZone}"
                                } else {
                                    null
                                },
                            )
                    return@mapNotNull RuleDraft(
                        ruleId = RuleIds.rule(3),
                        reason =
                            "The session on ${formatShortDate(session.date.toJavaLocalDate())}: ${problems.joinToString("; ")}. " +
                                "Shorten its work to fit the cap.",
                        citation = capsCitation(method),
                        target = null,
                        afterSteps = null,
                        currentValue = problems.joinToString("; "),
                        proposedValue = caps.joinToString("; "),
                        groupKey = null,
                        // The violation and caps too, so a rejection does not hide a changed breach.
                        comparedValues =
                            listOf(session.workout.id.toString(), session.date.toString(), formatDecimal(weekDistance)) + problems + caps,
                        date = session.date.toJavaLocalDate(),
                        subject = session,
                    )
                }
                RuleDraft(
                    ruleId = RuleIds.rule(3),
                    reason = "${problems.joinToString("; ").replaceFirstChar(Char::uppercase)}: run fewer repeats.",
                    citation = capsCitation(method),
                    target = session,
                    afterSteps = afterSteps,
                    currentValue = null,
                    proposedValue = null,
                    groupKey = null,
                    comparedValues = listOf(formatDecimal(weekDistance)),
                )
            }
    }

    /**
     * Rule 4 (Daniels, with a race date): I work in the three weeks before race week is re-paced to the plan's own T
     * pace (AC 56). When no step of the plan is labelled T there is no T pace to write, so each such session gets an
     * advisory with no edit instead. A plan without a race, even one holding a workout named a race, has none (SPEC
     * AC 183).
     */
    fun rule4(input: AnalysisInput): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        if (!input.planIntent.planType.hasRace) return emptyList()
        val raceDate = input.raceDate ?: return emptyList()
        val start = plan.folder.startDate?.toJavaLocalDate() ?: return emptyList()
        if (!Rule.R4.appliesTo(plan.method.id)) return emptyList()
        val t = plan.paces[Zone.T]
        val raceWeek = weekIndexFrom(start, raceDate)
        val weeks = raceWeek - NO_INTERVAL_WEEKS until raceWeek

        fun repaced(leaf: LeafStep) =
            when {
                WorkoutClassifier.leafZone(leaf) != Zone.I -> leaf
                // The label names the work kind in the derived title, so an `I` rep at T pace becomes a `T` rep.
                leaf.hasLabel(StepLabels.I) -> leaf.copy(label = StepLabels.T, pace = t)
                else -> leaf.copy(pace = t)
            }
        return plan.workouts
            .filter {
                it.weekIndex in weeks &&
                    it.kind != WorkoutKind.RACE &&
                    it.date >= input.today.toKotlinLocalDate() &&
                    Zone.I in it.zoneDistanceM
            }.mapNotNull { session ->
                val steps = session.workout.doc?.steps ?: return@mapNotNull null
                RuleDraft(
                    ruleId = RuleIds.rule(4),
                    reason =
                        "Interval (I) work within three weeks of race week peaks VO2max too late: run these reps at T pace instead." +
                            if (t == null) " The plan labels no T pace to write, so re-pace them by hand." else "",
                    citation = PHASE_CITATION,
                    target = session,
                    // Without a labelled T pace there is nothing to write: the session gets the advice alone.
                    afterSteps =
                        t?.let {
                            steps.map { node ->
                                when (node) {
                                    is LeafStep -> repaced(node)
                                    is RepeatBlock -> node.copy(steps = node.steps.map(::repaced))
                                }
                            }
                        },
                    currentValue = null,
                    proposedValue = null,
                    groupKey = raceDate.toString(),
                    comparedValues = listOfNotNull(raceDate.toString(), NO_T_PACE.takeIf { t == null }),
                )
            }
    }

    /**
     * Rule 6: in each week, the quality sessions (T or I for Daniels, sub-T for Singles) after the method's weekly
     * allowance for the athlete's run count each become easy running of equal duration (AC 58, 59). Races are exempt.
     */
    fun rule6(input: AnalysisInput): List<RuleDraft> {
        val plan = input.plan ?: return emptyList()
        val method = plan.method
        val qualityZones = if (method.id == MethodId.DANIELS) setOf(Zone.T, Zone.I) else setOf(Zone.SUB_T)
        val allowed = method.maxQualitySessionsPerWeek(input.runsPerWeek)
        return (0 until plan.weekCount).flatMap { i ->
            val weekStart =
                plan.folder.startDate
                    ?.toJavaLocalDate()
                    ?.plusDays(DAYS_PER_WEEK * i.toLong())
            plan
                .week(i)
                .filter { w -> w.kind != WorkoutKind.RACE && w.zoneDistanceM.keys.any { it in qualityZones } }
                .sortedWith(compareBy({ it.date }, { it.workout.id }))
                .drop(allowed)
                .filter { it.date >= input.today.toKotlinLocalDate() && it.workout.doc != null }
                .map { session ->
                    RuleDraft(
                        ruleId = RuleIds.rule(6),
                        reason =
                            "More than ${countOf(allowed, "quality session")} this week at " +
                                "${input.runsPerWeek} runs a week: run this one easy for the same time.",
                        citation = qualityDaysCitation(method),
                        target = session,
                        afterSteps = listOf(easyOfEqualDuration(plan, session)),
                        currentValue = null,
                        proposedValue = null,
                        groupKey = weekStart.toString(),
                        comparedValues = listOf(allowed.toString(), input.runsPerWeek.toString()),
                    )
                }
        }
    }

    /**
     * One card when the athlete's threshold pace setting is missing or more than a second per mile off the anchor
     * VDOT's T pace (AC 61); skipped without an anchor. It shows its [ThresholdBasis] (SPEC AC 87) and can be accepted
     * only when its anchor is a race or marked hard effort and a Run sport-settings record exists to write to (SPEC AC
     * 91); a hand-entered result never changes the setting. The anchor is within the lookback window by construction
     * (`AnchorSelector.candidates`). Its pace figures carry no unit: the screen shows them in the user's display unit.
     */
    fun threshold(input: AnalysisInput): List<RuleDraft> {
        val vdot = input.anchorVdot ?: return emptyList()
        val t = Vdot.paceSecPerMi(vdot, ZonePoint.T)
        val setting = input.thresholdPaceSetting
        if (setting != null && abs(t - setting) <= THRESHOLD_TOLERANCE_SEC_PER_MI) return emptyList()
        val current = setting?.let { formatPace(it) + "/mi" } ?: "not set"
        val proposed = formatPace(t) + "/mi"
        val anchor = input.anchor
        val basis =
            anchor?.let {
                val normalised = AnchorSelector.normalise(it)
                ThresholdBasis(
                    anchorName = input.anchorName ?: it.source.label,
                    anchorDate = it.date,
                    distanceM = normalised.distanceM,
                    timeSec = normalised.timeSec.roundToInt(),
                    vdot = vdot,
                    tPaceSecPerMi = t,
                    planTPace = input.plan?.paces?.get(Zone.T),
                    settingSecPerMi = setting,
                )
            }
        val settingsId = input.thresholdSettingsId
        val write =
            if (anchor != null && anchor.source in WRITABLE_ANCHOR_SOURCES && settingsId != null) {
                SuggestionAction.WriteThreshold(settingsId, t, anchor, setting)
            } else {
                null
            }
        return listOf(
            RuleDraft(
                ruleId = RuleIds.THRESHOLD,
                reason = "The Run threshold pace setting does not match the T pace of the anchor VDOT.",
                citation = THRESHOLD_CITATION,
                target = null,
                afterSteps = null,
                currentValue = current,
                proposedValue = proposed,
                groupKey = null,
                comparedValues = listOf(current, proposed),
                action = write,
                threshold = basis,
            ),
        )
    }

    /** Whether [session] keeps the method's per-session caps for its week of [plan], as rule 3 judges them (AC 50–54). */
    fun withinCaps(
        plan: AnalysedPlan,
        session: ClassifiedWorkout,
    ): Boolean =
        zonesOverCap(plan.method, session, weekDistance(plan, session.weekIndex)).isEmpty() && !overThresholdTime(plan.method, session)

    private fun weekDistance(
        plan: AnalysedPlan,
        week: Int,
    ): Double = plan.week(week).sumOf { it.zoneDistanceM.values.sum() }

    private fun zoneDistance(
        session: ClassifiedWorkout,
        zone: Zone,
    ): Double = session.zoneDistanceM[zone] ?: 0.0

    private fun zonesOverCap(
        method: TrainingMethod,
        session: ClassifiedWorkout,
        weekDistance: Double,
    ): List<Zone> =
        method.sessionZoneCaps
            .filter { (zone, cap) ->
                zoneDistance(session, zone) > cap * weekDistance + VOLUME_EPSILON
            }.keys
            .toList()

    private fun overThresholdTime(
        method: TrainingMethod,
        session: ClassifiedWorkout,
    ): Boolean = (session.zoneTimeSec[method.thresholdZone] ?: 0.0) > method.thresholdMaxSecPerSession + VOLUME_EPSILON

    /**
     * [session]'s steps with the repeat blocks holding [zones] work cut to the rep counts (at least one each) that
     * bring the session within its caps (the week's distance shrinking with it) while keeping the most volume; null
     * when no rep counts do. Up to [MAX_REP_COMBINATIONS] combinations every one is tried, so one block is never cut
     * further than the caps need; beyond that, rep counts come from imported workouts and could be huge, so every block
     * starts at one rep and each in turn gets back the most reps that fit by binary search, keeping the work bounded.
     */
    private fun fewerReps(
        plan: AnalysedPlan,
        session: ClassifiedWorkout,
        weekDistance: Double,
        zones: List<Zone>,
    ): List<StepNode>? {
        val steps = checkNotNull(session.workout.doc).steps
        val blocks =
            steps.indices.filter { i ->
                (steps[i] as? RepeatBlock)?.steps?.any { WorkoutClassifier.leafZone(it) in zones } == true
            }
        if (blocks.none { (steps[it] as RepeatBlock).reps > 1 }) return null

        fun fit(candidate: List<StepNode>): ClassifiedWorkout? {
            val cut = reclassified(plan, session, candidate)
            val week = weekDistance - session.zoneDistanceM.values.sum() + cut.zoneDistanceM.values.sum()
            return cut.takeIf { zonesOverCap(plan.method, it, week).isEmpty() && !overThresholdTime(plan.method, it) }
        }

        fun withReps(
            current: List<StepNode>,
            i: Int,
            reps: Int,
        ) = current.toMutableList().also { it[i] = (current[i] as RepeatBlock).copy(reps = reps) }

        var combinations = 1L
        for (i in blocks) combinations = minOf(combinations * (steps[i] as RepeatBlock).reps, MAX_REP_COMBINATIONS + 1L)
        if (combinations > MAX_REP_COMBINATIONS) {
            // Start every block at one rep; if even that does not fit, nothing does. Then give each block in turn back
            // the most reps that still fit, so no block can take another rep at the end and none is cut needlessly.
            var current = blocks.fold(steps) { acc, i -> withReps(acc, i, 1) }
            if (fit(current) == null) return null
            for (i in blocks) {
                // Fewer reps never add work, so the fitting rep counts of one block are a prefix from 1.
                var low = 2
                var high = (steps[i] as RepeatBlock).reps
                while (low <= high) {
                    val mid = (low + high) / 2
                    val candidate = withReps(current, i, mid)
                    if (candidate != steps && fit(candidate) != null) {
                        current = candidate
                        low = mid + 1
                    } else {
                        high = mid - 1
                    }
                }
            }
            return current
        }

        var best: List<StepNode>? = null
        var bestVolume = Double.NEGATIVE_INFINITY

        fun visit(
            k: Int,
            current: List<StepNode>,
        ) {
            if (k == blocks.size) {
                val cut = if (current == steps) null else fit(current)
                if (cut != null && cut.volume > bestVolume + VOLUME_EPSILON) {
                    best = current
                    bestVolume = cut.volume
                }
                return
            }
            val i = blocks[k]
            for (reps in (steps[i] as RepeatBlock).reps downTo 1) visit(k + 1, withReps(current, i, reps))
        }
        visit(0, steps)
        return best
    }

    /** [session] classified again with [steps], for its zone volumes. */
    private fun reclassified(
        plan: AnalysedPlan,
        session: ClassifiedWorkout,
        steps: List<StepNode>,
    ): ClassifiedWorkout {
        val workout = session.workout.copy(doc = WorkoutDoc(steps))
        return WorkoutClassifier
            .classify(
                plan.folder,
                listOf(workout),
                plan.method,
                null,
                plan.paces,
                distanceUnit = plan.distanceUnit,
                walksCounted = plan.walksCounted,
            ).workouts
            .single()
    }

    private fun minutes(seconds: Double): String = formatDecimal(seconds / SECONDS_PER_MINUTE)

    private fun capsCitation(method: TrainingMethod): String =
        when (method.id) {
            MethodId.DANIELS ->
                "Daniels' Running Formula ch. 4 (T, I and R volume capped per single workout as a share of weekly mileage; " +
                    "about 30 minutes of threshold work at most)"
            MethodId.SINGLES -> "Copeland, The Norwegian Singles Method ch. 4 (sub-threshold sessions kept to a fixed amount of work)"
        }

    private fun qualityDaysCitation(method: TrainingMethod): String =
        when (method.id) {
            MethodId.DANIELS -> "Daniels' Running Formula ch. 13 (quality days need recovery between them; one a week here)"
            MethodId.SINGLES -> "Copeland, The Norwegian Singles Method ch. 3 (two sub-threshold days, a third only with six or more runs)"
        }
}
