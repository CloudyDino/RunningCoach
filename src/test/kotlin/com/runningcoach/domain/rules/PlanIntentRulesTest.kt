package com.runningcoach.domain.rules

import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanGenerator
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanRequest
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlannedWorkout
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.Rule
import com.runningcoach.domain.RunVolume
import com.runningcoach.domain.SinglesMethod
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.formatShortDate
import com.runningcoach.domain.formatVolume
import com.runningcoach.domain.hasLabel
import com.runningcoach.domain.volume
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.withBasis
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Rules 1, 2, 4 and 5 judging a plan by its intent (SPEC AC 180, 181, 183, 218, 223, 234; RR-2). */
class PlanIntentRulesTest {
    private val daniels = DanielsMethod()

    /** A 12-week, 5-run Daniels race plan from 30 mi a week, under no effective ceiling. */
    private val plain = PlanFixtures.generate(request(daniels))

    @Test
    fun `rule 1 proposes nothing for a down week, the week after, an away, return-window or limited week, or a Post-race plan (AC 180)`() {
        val raised = raised(plain, WEEK)
        val weekStart = monday(WEEK)
        val exempting =
            mapOf(
                "down week" to PlanIntent(downWeekIndexes = setOf(WEEK)),
                "week after a down week" to PlanIntent(downWeekIndexes = setOf(WEEK - 1)),
                "away-scaled week" to PlanIntent(awayStretches = listOf(DateStretch(weekStart.plusDays(2), weekStart.plusDays(2)))),
                // A 5-day stretch ending the Sunday before: its easy-only return window runs Monday to Friday.
                "return-window week" to PlanIntent(awayStretches = listOf(DateStretch(weekStart.minusDays(5), weekStart.minusDays(1)))),
                "limited week" to PlanIntent(limitedStretches = listOf(DateStretch(weekStart.plusDays(2), weekStart.plusDays(3)))),
                "Post-race plan" to PlanIntent(planType = PlanType.POST_RACE),
            )

        assertEquals(setOf(weekStart.toString()), rule1Weeks(raised, plain.intent), "the raised week is flagged without an exemption")
        exempting.forEach { (kind, intent) -> assertEquals(emptySet(), rule1Weeks(raised, intent), kind) }
        assertEquals(emptyList(), PlanFixtures.analyse(raised, PlanIntent(planType = PlanType.POST_RACE)).filter { it.ruleId == R1 })
        // A weekday-limited date is part of the run pattern, not a limited day, and exempts nothing (AC 233).
        val weekdayLimited =
            PlanIntent(
                limitedWeekdays =
                    mapOf(
                        kotlinx.datetime.DayOfWeek.THURSDAY to null,
                        kotlinx.datetime.DayOfWeek.TUESDAY to 1800,
                    ),
            )
        assertEquals(setOf(weekStart.toString()), rule1Weeks(raised, weekdayLimited), "AC 233")
    }

    @Test
    fun `rule 5 compares no week holding an away, return-window or limited day, nor any week against it (AC 181)`() {
        // A half, whose taper week comes before race week (a 10K tapers in race week alone).
        val plain = PlanFixtures.generate(request(daniels, raceDistanceM = HALF_MARATHON_M))
        val peak = plain.spec.peakWeekIndex

        // Race week is judged by its training, the race left out.
        fun volume(
            p: GeneratedPlan,
            week: Int,
        ) = p.workouts.filter { it.weekIndex == week && it.kind != WorkoutKind.RACE }.sumOf { it.volume }
        val over = { week: Int -> volume(plain, peak) - volume(plain, week) + 3 * METERS_PER_MILE }
        // Weeks above the peak (the half's taper week, a build week) and race week as high as the taper week.
        val aboveThePeak = raised(plain, peak + 1, over(peak + 1))
        val buildAboveThePeak = raised(plain, peak - 2, over(peak - 2))
        val notFalling = raised(plain, peak + 2, volume(plain, peak + 1) - volume(plain, peak + 2))
        val firstTaperDay = monday(peak + 1, plain).plusDays(2)
        val oneDay = listOf(DateStretch(firstTaperDay, firstTaperDay))
        // A 3-day stretch Friday to Sunday: its easy-only return window holds Monday to Wednesday of the week after.
        val endingSundayBefore = { week: Int -> listOf(DateStretch(monday(week, plain).minusDays(3), monday(week, plain).minusDays(1))) }
        // Each kind of day, exempting the week compared and then the week compared against, each a break without it.
        val cases =
            listOf(
                Triple("away", aboveThePeak, PlanIntent(awayStretches = oneDay)),
                Triple("away", notFalling, PlanIntent(awayStretches = oneDay)),
                Triple("limited", aboveThePeak, PlanIntent(limitedStretches = oneDay)),
                Triple("limited", notFalling, PlanIntent(limitedStretches = oneDay)),
                // The stretch itself lies in the week before the one judged: only its return window exempts that one.
                Triple("return window", buildAboveThePeak, PlanIntent(awayStretches = endingSundayBefore(peak - 2))),
                Triple("return window", notFalling, PlanIntent(awayStretches = endingSundayBefore(peak + 1))),
            )

        for ((kind, plan, intent) in cases) {
            assertEquals(1, rule5(plan, plain.intent).size, "$kind: a break without it")
            assertEquals(emptyList(), rule5(plan, intent.copy(taperWeeks = plain.intent.taperWeeks)), kind)
        }
        val downWeeks = PlanFixtures.generate(request(daniels, downWeekEvery = 3))
        assertTrue(downWeeks.weeks.any { it.downWeek && it.index < downWeeks.spec.peakWeekIndex }, "a pre-peak down week")
        assertEquals(emptyList(), rule5(downWeeks, downWeeks.intent))
    }

    @Test
    fun `rule 5 compares neither a down week after the peak nor the week after it, which rebounds from it (AC 180, TEST-2)`() {
        // A marathon's two taper weeks; the first cut to a down week's size, so the second rebounds above it.
        val marathon = PlanFixtures.generate(request(daniels, raceDistanceM = MARATHON_M))
        val down = marathon.spec.peakWeekIndex + 1
        val long = marathon.workouts.single { it.weekIndex == down && it.kind == WorkoutKind.LONG }
        val cut = marathon.weekVolume(down) - marathon.weekVolume(down + 1) + 2 * METERS_PER_MILE
        val rebound = PlanFixtures.withRun(marathon, long.date.toJavaLocalDate(), long.volume - cut)
        val intent = marathon.intent

        assertTrue(rebound.weekVolume(down + 1) > rebound.weekVolume(down), "the week after the down week rebounds")
        assertEquals(1, rule5(rebound, intent).size, "a rebound without the down week recorded")
        assertEquals(emptyList(), rule5(rebound, intent.copy(downWeekIndexes = setOf(down))), "the down week and the week after it")
        // Recorded a week earlier, the down week's following week is the cut one, and the rebound is still judged.
        assertEquals(1, rule5(rebound, intent.copy(downWeekIndexes = setOf(down - 2))).size, "a down week elsewhere")
    }

    @Test
    fun `rules 4 and 5 judge nothing in a Base, Maintenance or Post-race plan, even with a race-dated workout (AC 183)`() {
        // A 10-week Daniels Base plan whose T sessions are hand-edited to I, judged against a race on its last Sunday.
        val base = PlanFixtures.generate(request(daniels, planType = PlanType.BASE))
        val raceDate = base.spec.endDate.toJavaLocalDate()
        val intervals =
            base.copy(
                workouts =
                    base.workouts.map { w ->
                        if (w.kind != WorkoutKind.QUALITY) return@map w
                        val steps =
                            w.steps.map { node ->
                                if (node is RepeatBlock) node.copy(steps = node.steps.map(::asInterval)) else node
                            }
                        w.copy(steps = steps)
                    },
            )
        val judged = { intent: PlanIntent ->
            PlanFixtures
                .analyse(intervals, intent, raceDate)
                .map { it.ruleId }
                .filter { it == R4 || it == R5 }
                .toSet()
        }

        assertEquals(setOf(R4, R5), judged(base.intent.copy(planType = PlanType.RACE)))
        assertEquals(setOf(R4, R5), judged(PlanIntent.NONE), "without an intent, the race date decides")
        for (type in listOf(PlanType.BASE, PlanType.MAINTENANCE, PlanType.POST_RACE)) {
            assertEquals(emptySet(), judged(base.intent.copy(planType = type)), "$type")
        }
    }

    @Test
    fun `rule 1 holds a plan to its stored week levels over levels from its basis, and recomputes without them (AC 218)`() {
        val flat = plain.intent.copy(levels = plain.intent.levels?.copy(weeks = List(plain.spec.fullWeeks) { plain.spec.currentVolume }))
        val rising =
            plain.spec.weekIndex(
                plain.intent.levels
                    ?.weeks
                    .orEmpty()
                    .indexOfFirst { it > plain.spec.currentVolume } + 1,
            )

        assertTrue(rising in plain.spec.leadInWeeks..plain.spec.peakWeekIndex, "the plan's levels rise before its peak")
        assertTrue(monday(rising).toString() in rule1Weeks(plain, flat), "stored flat levels flag the first rise")
        assertEquals(emptySet(), rule1Weeks(plain, plain.intent), "the generator's own levels")
        assertEquals(emptySet(), rule1Weeks(plain, plain.intent.copy(levels = null)), "recomputed")
    }

    @Test
    fun `rule 1 starts full week 1 from the stored level before it, not the basis's current volume (AC 218)`() {
        val step = ProgressionRule.perSessionStep(daniels.volumeUnit, plain.bands.e.fastSecPerMi)
        val before = plain.spec.currentVolume - 2 * step
        val raised = raised(plain, plain.spec.weekIndex(1))
        val after = { intent: PlanIntent ->
            PlanFixtures
                .analyse(raised, intent)
                .filter { it.ruleId == R1 && it.groupId?.substringAfter("|") == monday(plain.spec.weekIndex(1)).toString() }
                .map { it.reason }
                .toSet()
        }
        val allowsAfter = { level: Double -> "weekly level going in is ${formatVolume(daniels, level)}" }

        assertTrue(plain.intent.levels?.beforeWeek1 == plain.spec.currentVolume, "the generator stores the basis's volume")
        assertTrue(after(plain.intent).isNotEmpty() && after(plain.intent).all { allowsAfter(plain.spec.currentVolume) in it })
        val stored = after(plain.intent.copy(levels = plain.intent.levels?.copy(beforeWeek1 = before)))
        assertTrue(stored.isNotEmpty() && stored.all { allowsAfter(before) in it }, "$stored")
    }

    @Test
    fun `a full week past the stored levels is held to the last of them (AC 218)`() {
        val levels =
            plain.intent.levels
                ?.weeks
                .orEmpty()
        // Stored through the first rise only: every later week is judged against that risen level.
        val stored = levels.take(levels.indexOfFirst { it > plain.spec.currentVolume } + 1)
        val tolerance = ProgressionRule.roundingTolerance(daniels.volumeUnit)
        val over = { level: (Int) -> Double ->
            (stored.size until plain.spec.fullWeeks)
                .map(plain.spec::weekIndex)
                .filter { i ->
                    val running = plain.workouts.filter { it.weekIndex == i && it.kind != WorkoutKind.RACE }.sumOf { it.volume }
                    running > level(i - plain.spec.leadInWeeks) + tolerance + 1e-6
                }.map { monday(it).toString() }
                .toSet()
        }
        val pastTheList = over { stored.last() }

        assertTrue(stored.size < levels.size && stored.last() > stored.first(), "$stored")
        assertTrue(pastTheList.isNotEmpty() && pastTheList != over { stored.first() }, "the fixture tells last from first")
        assertEquals(pastTheList, rule1Weeks(plain, plain.intent.copy(levels = plain.intent.levels?.copy(weeks = stored))))
    }

    @Test
    fun `a plan built in the plan builder gets the same rule 1 output with and without its stored levels (AC 234)`() {
        val plans =
            listOf(
                plain,
                PlanFixtures.generate(request(SinglesMethod(), downWeekEvery = 4)),
                PlanFixtures.generate(request(daniels, planType = PlanType.BASE)),
                PlanFixtures.generate(request(SinglesMethod(), planType = PlanType.MAINTENANCE)),
            )
        for (plan in plans) {
            val raised = raised(plan, WEEK)
            val rule1 = { intent: PlanIntent -> PlanFixtures.analyse(raised, intent).filter { it.ruleId == R1 }.map { it.reason } }
            val stored = rule1(plan.intent)

            assertTrue(stored.isNotEmpty(), "${plan.spec.goal.type} ${plan.spec.method.id}: the raised week is flagged")
            assertEquals(
                stored,
                rule1(plan.intent.copy(levels = null)),
                "${plan.spec.goal.type} ${plan.spec.method.id}",
            )
        }
    }

    @Test
    fun `rule 2 leaves out weeks holding a recorded away day or return-window day and judges every other week (AC 223)`() {
        // Long runs past the share in weeks 2, 4 and 6: the first two take the method's exceptions, so week 6 is flagged.
        val tooLong = listOf(2, 4, 6).fold(plain) { p, week -> longRun(p, week) }
        val rule2Weeks = { intent: PlanIntent ->
            PlanFixtures
                .analyse(tooLong, intent)
                .filter { it.ruleId == R2 }
                .mapNotNull { it.targetDate?.toJavaLocalDate()?.let(::weekOf) }
                .toSet()
        }
        val awayDay = monday(2).plusDays(2)

        assertEquals(setOf(6), rule2Weeks(plain.intent))
        assertEquals(emptySet(), rule2Weeks(PlanIntent(awayStretches = listOf(DateStretch(awayDay, awayDay)))), "away week")
        // A 5-day stretch ending the Sunday before week 2: its return window holds week 2's first days.
        assertEquals(
            emptySet(),
            rule2Weeks(PlanIntent(awayStretches = listOf(DateStretch(monday(2).minusDays(5), monday(2).minusDays(1))))),
        )
        assertEquals(setOf(6), rule2Weeks(PlanIntent(limitedStretches = listOf(DateStretch(awayDay, awayDay)))), "a limited week is judged")
        assertEquals(setOf(6), rule2Weeks(PlanIntent(downWeekIndexes = setOf(2))), "a down week is judged")
    }

    @Test
    fun `a hand-edited run one step above the generator's guard after a down week is flagged by the replaced week's longest run (RR-2)`() {
        // 30 mi a week with an 18 mi recent long run: every guard is 19 mi, above the plan's own long runs.
        val request =
            request(daniels, downWeekEvery = 3).withBasis {
                copy(
                    recentLongestRun =
                        18 * METERS_PER_MILE,
                )
            }
        val plan = PlanFixtures.generate(request)
        val off = PlanGenerator.generate(plan.spec.copy(downWeekEvery = null))
        val down = plan.weeks.first { it.downWeek }.index
        val after = down + 1
        val guard = PlanFixtures.perRunGuards(plan, off)[after]
        val step = ProgressionRule.perSessionStep(daniels.volumeUnit, plan.bands.e.fastSecPerMi)
        val day =
            plan.workouts
                .first { it.weekIndex == after && it.kind == WorkoutKind.EASY }
                .date
                .toJavaLocalDate()
        // A run as long the day before it, so the spike guard holds the edited run to nothing and only rule 1's per-run
        // limit judges it (a run over both gets the spike guard's card alone).
        val edited =
            PlanFixtures.withRun(plan, day, guard + step).let {
                it.copy(
                    spec = it.spec.withBasis { copy(recentRuns = listOf(RunVolume(day.minusDays(1).toKotlinLocalDate(), guard + step))) },
                )
            }
        val flagged = { intent: PlanIntent ->
            PlanFixtures.analyse(edited, intent).any { it.ruleId == R1 && "on ${formatShortDate(day)} is" in it.reason }
        }

        assertEquals(off.workouts.filter { it.weekIndex == down }.maxOf { it.volume }, plan.intent.replacedLongestRuns[down])
        assertTrue(plan.intent.replacedLongestRuns.getValue(down) + step < guard + 1e-6, "the replaced week is under its own guard")
        PlanFixtures.assertIntentHolds(plan)
        assertTrue(flagged(plan.intent), "flagged by the replaced week's longest run")
        // Without the replaced week's longest run, the down week stands in at its own limit, a step more lenient.
        assertTrue(!flagged(plan.intent.copy(replacedLongestRuns = emptyMap())))
    }

    /** [plan] with [extra] more volume in week [week]: an easy run added on its first day without one. */
    private fun raised(
        plan: GeneratedPlan,
        week: Int,
        extra: Double = RAISE_MILES * METERS_PER_MILE,
    ): GeneratedPlan {
        val unit = plan.spec.method.volumeUnit
        val amount = if (unit == daniels.volumeUnit) extra else extra / METERS_PER_MILE * RAISE_MINUTES_PER_MILE * 60
        val free =
            DayOfWeek.entries.map { monday(week, plan).with(it) }.first { date ->
                plan.workouts.none {
                    it.date.toJavaLocalDate() ==
                        date
                }
            }
        return PlanFixtures.withRun(plan, free, amount)
    }

    /**
     * [plan] with week [week]'s long run at half the week's volume, its easy runs' first steps shortened in proportion
     * to make up for it, so the week's volume is unchanged and rule 1, which would cut the long run itself, has no card
     * on it.
     */
    private fun longRun(
        plan: GeneratedPlan,
        week: Int,
    ): GeneratedPlan {
        val unit = plan.spec.method.volumeUnit
        val first = { w: PlannedWorkout -> (w.steps.first() as LeafStep).volume(unit) }
        val long = plan.workouts.single { it.weekIndex == week && it.kind == WorkoutKind.LONG }
        val easy = plan.workouts.filter { it.weekIndex == week && it.kind == WorkoutKind.EASY }
        val added = plan.weekVolume(week) / 2 - long.volume
        val easyFirst = easy.sumOf(first)
        val longer = PlanFixtures.withRun(plan, long.date.toJavaLocalDate(), first(long) + added)
        return easy.fold(longer) { p, run -> PlanFixtures.withRun(p, run.date.toJavaLocalDate(), first(run) * (1 - added / easyFirst)) }
    }

    /** The week start of each week rule 1 cuts on [plan] judged with [intent]. */
    private fun rule1Weeks(
        plan: GeneratedPlan,
        intent: PlanIntent,
    ): Set<String> =
        PlanFixtures
            .analyse(plan, intent)
            .filter { it.ruleId == R1 }
            .mapNotNull { it.groupId?.substringAfter("|") }
            .toSet()

    private fun rule5(
        plan: GeneratedPlan,
        intent: PlanIntent,
    ): List<Suggestion> = PlanFixtures.analyse(plan, intent).filter { it.ruleId == R5 }

    private fun asInterval(leaf: LeafStep): LeafStep =
        if (leaf.hasLabel(StepLabels.T)) leaf.copy(label = StepLabels.I, pace = checkNotNull(plain.bands.i)) else leaf

    private fun monday(
        week: Int,
        plan: GeneratedPlan = plain,
    ): LocalDate =
        plan.spec.folderStart
            .toJavaLocalDate()
            .plusWeeks(week.toLong())

    private fun weekOf(date: LocalDate): Int =
        (
            (
                date.toEpochDay() -
                    plain.spec.folderStart
                        .toJavaLocalDate()
                        .toEpochDay()
            ) /
                DayOfWeek.entries.size
        ).toInt()

    private fun request(
        method: TrainingMethod,
        downWeekEvery: Int? = null,
        planType: PlanType = PlanType.RACE,
        raceDistanceM: Double = TEN_K_M,
    ): PlanRequest =
        PlanFixtures.request(
            method,
            weeks = 12,
            runsPerWeek = 5,
            raceDistanceM = raceDistanceM,
            currentVolume = RAISE_BASE_MILES * if (method.volumeUnit == daniels.volumeUnit) METERS_PER_MILE else 600.0,
            downWeekEvery = downWeekEvery,
            planType = planType,
        )

    private companion object {
        // The week the rule 1 cases raise, a full week before any down week, and how much they add to it.
        const val WEEK = 2
        const val RAISE_MILES = 3.0
        const val RAISE_MINUTES_PER_MILE = 10.0
        const val RAISE_BASE_MILES = 30.0
        val R1 = Rule.R1.id
        val R2 = Rule.R2.id
        val R4 = Rule.R4.id
        val R5 = Rule.R5.id
    }
}
