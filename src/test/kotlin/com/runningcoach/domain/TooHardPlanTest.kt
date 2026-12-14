package com.runningcoach.domain

import com.runningcoach.app.DtoMapping
import com.runningcoach.app.realignInput
import com.runningcoach.app.revisable
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.rules.LayoffRule
import com.runningcoach.testing.PlanFixtures
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinLocalDateTime
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The too-hard Realign card (too-hard SPEC AC 5–27, rulings R1–R4) on synthetic Daniels plans from Monday 15 Feb 2027,
 * five runs a week, for an athlete who ran a steady week before the plan; by default analysed on Thursday 4 Mar, after
 * two completed plan weeks.
 */
class TooHardPlanTest {
    private val method = DanielsMethod()
    private val unit = VolumeUnit.DISTANCE_M
    private val planStart = LocalDate.of(2027, 2, 15)
    private val today = planStart.plusWeeks(2).plusDays(3)
    private val mile = METERS_PER_MILE
    private val tolerance = ProgressionRule.roundingTolerance(unit)

    // A five-run build rise: a mile a weekly run.
    private val rise = ProgressionRule.buildRise(RUNS, mile)

    // A tenth of a mile, the unit the generator sizes runs in.
    private val unitVolume = ProgressionRule.roundingUnit(unit, DistanceUnit.MI)

    private val preRunDays = listOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.THURSDAY, DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)

    private fun run(
        date: LocalDate,
        distance: Double,
    ) = RunActivity(
        "a$date",
        date.atTime(7, 0).toKotlinLocalDateTime(),
        "Run",
        distance,
        (distance / mile * 600).toInt(),
        null,
        false,
        null,
    )

    /** [miles] a week over five runs in each week from [from]'s Monday, the runs before [until] only. */
    private fun steady(
        miles: Double,
        from: LocalDate,
        until: LocalDate,
    ): List<RunActivity> =
        generateSequence(mondayOnOrBefore(from)) { it.plusWeeks(1) }
            .takeWhile { it < until }
            .flatMap { monday -> preRunDays.map { monday.with(it) } }
            .filter { it < until }
            .map { run(it, miles * mile / RUNS) }
            .toList()

    /** Ten steady weeks of [miles] before the plan's start. */
    private fun prePlan(miles: Double = PRE_MILES): List<RunActivity> = steady(miles, planStart.minusWeeks(PRE_WEEKS), planStart)

    /** [plan]'s workouts run at [share] of their volume on their days before [until], from [from]. */
    private fun followed(
        plan: AnalysedPlan,
        share: Double,
        until: LocalDate,
        from: LocalDate = LocalDate.MIN,
    ): List<RunActivity> =
        plan.workouts.filter { it.date.toJavaLocalDate() in from..<until }.map {
            run(
                it.date.toJavaLocalDate(),
                it.volume * share,
            )
        }

    private fun analysed(plan: GeneratedPlan): AnalysedPlan {
        val spec = plan.spec
        return WorkoutClassifier.classify(
            plan.previewFolder,
            plan.written(),
            method,
            spec.raceDate,
            requestedStartDate = spec.startDate,
        )
    }

    /**
     * A plan of [goal] from [start] for the athlete with [history] before it, built from their basis then, or from a
     * typed [current] volume, to the [ceiling] typed, else the default target, with down weeks every [downWeekEvery].
     */
    private fun plan(
        goal: PlanGoalInput = PlanGoalInput.Base(BASE_WEEKS),
        history: List<RunActivity> = prePlan(),
        current: Double? = null,
        ceiling: Double? = null,
        start: LocalDate = planStart,
        downWeekEvery: Int? = null,
    ): GeneratedPlan {
        val built = Analytics.volumeBasis(history, start.toKotlinLocalDate(), unit, emptyList(), emptyList())
        val basis = current?.let { built.copy(currentVolume = it, currentVolumeEdited = true) } ?: built
        val request =
            PlanFixtures
                .request(method, runsPerWeek = RUNS, downWeekEvery = downWeekEvery)
                .copy(goal = goal, today = start.minusDays(3).toKotlinLocalDate(), startDate = start.toKotlinLocalDate(), basis = basis)
        return PlanFixtures.generate(request.copy(volumeCeiling = ceiling ?: PlanRequestValidator.defaultCeiling(request)))
    }

    // The Saturday of the plan's 16th week.
    private val raceDay = planStart.plusWeeks(15).with(DayOfWeek.SATURDAY)

    /** A 10K on [raceDay]. */
    private fun race() = PlanGoalInput.Race(raceDay.toKotlinLocalDate(), TEN_K_M)

    private fun record(plan: GeneratedPlan): PlanRecord = DtoMapping.planRecord(plan, FOLDER_ID, OWNER, OWNER)

    /** [plan]'s record as one built with no past-year peak, so only today's 52 weeks set the cap (COR-1). */
    private fun noBuildPeak(plan: GeneratedPlan): PlanRecord = record(plan).copy(buildPeakWeek = 0.0)

    /**
     * The analysis on [day] of [plan], judged by [intent] and the [basis] it was built from, with the [history] run
     * before it, the athlete's basis from that history unless [athleteBasis] is given; for [athlete], whose applied plan
     * it is unless not [applied].
     */
    private fun input(
        plan: GeneratedPlan,
        history: List<RunActivity>,
        day: LocalDate = today,
        athleteBasis: ProgressionBasis = Analytics.volumeBasis(history, day.toKotlinLocalDate(), unit, emptyList(), emptyList()),
        analysed: AnalysedPlan = analysed(plan),
        intent: PlanIntent = plan.intent,
        basis: ProgressionBasis = plan.spec.basis,
        record: PlanRecord = record(plan),
        applied: Boolean = true,
        athlete: String = OWNER,
        reports: List<InjuryReport> = emptyList(),
    ): AnalysisInput =
        AnalysisInput(
            today = day.toKotlinLocalDate(),
            plan = analysed,
            methodKnown = true,
            runsPerWeek = RUNS,
            volumeCeiling = plan.spec.volumeCeiling,
            activities = history,
            activitiesFrom = day.minusWeeks(LOOKBACK_WEEKS.toLong()).toKotlinLocalDate(),
            wellness = emptyList(),
            injuryReports = reports,
            anchorVdot = null,
            thresholdPaceSetting = null,
            raceDate = plan.spec.raceDate,
            completedWorkouts = emptyList(),
            rejectedFingerprints = emptySet(),
            athleteBasis = athleteBasis,
            planBasis = basis,
            anchor = PlanFixtures.FIVE_K_ANCHOR,
            planIntent = intent,
            revisable = revisable(record, applied, athlete, OWNER),
            realignInput = realignInput(record, applied, athlete, OWNER),
        )

    private fun realignCards(input: AnalysisInput): List<Suggestion> = RulesEngine.analyse(input).filter { it.ruleId == RuleIds.REALIGN }

    private fun proposalOf(card: Suggestion): RealignProposal = (card.action as SuggestionAction.Realign).proposal

    /** The too-hard card's reason: why the plan is too hard ([RISES], [PEAK] or [ran]), then from when it rebuilds (QA-12). */
    private fun tooHardReason(
        day: String,
        why: String,
    ) = "This plan is above your recent running: $why Rebuild from $day."

    /** The under-completed weeks' reason, the share of their plan run in whole percent. */
    private fun ran(percent: Int) = "you ran about $percent% of the last two weeks' plan."

    /** Week [i] of [plan] with its races left out, as the too-hard check reads it. */
    private fun training(
        plan: AnalysedPlan,
        i: Int,
    ): Double = plan.week(i).filter { it.kind != WorkoutKind.RACE }.sumOf { it.volume }

    /** A Base plan built from a typed 30 mi current volume for an athlete who ran 12 mi weeks: too hard every way. */
    // An overreached plan is too hard for the progression, not for being under-run: the spike guard holds its first runs to
    // 1.3 times the athlete's 2.4 mi runs, so their 12 mi weeks keep up with those, and its later weeks still rise past
    // what their running allows.
    private fun overreached(): Pair<GeneratedPlan, List<RunActivity>> {
        val history = prePlan(12.0)
        return plan(history = history, current = 30 * mile, ceiling = 40 * mile) to history
    }

    @Test
    fun `AC 12, 17, 23 a Base plan built from a typed volume well above the athlete's running gets one Rebuild-from-today card`() {
        val (plan, pre) = overreached()
        // The athlete keeps running their own 12 mi weeks.
        val history = pre + steady(12.0, planStart, today)

        val card = realignCards(input(plan, history)).single()

        assertEquals(tooHardReason("today", RISES), card.reason)
        val proposal = proposalOf(card)
        assertEquals(listOf(RealignOption.REBUILD), proposal.options, "no layoff, no shift")
        assertEquals(RealignOption.REBUILD, proposal.option)
        val rebuilt = assertNotNull(proposal.plan, "${proposal.failingChecks}").spec
        assertEquals(today, rebuilt.startDate.toJavaLocalDate())
        assertEquals(
            Analytics.volumeBasis(history, today.toKotlinLocalDate(), unit, emptyList(), emptyList()).currentVolume,
            rebuilt.currentVolume,
        )
        assertTrue(card.writable, "${proposal.failingChecks}")
    }

    @Test
    fun `a NORMAL marked injury keeps zero plan weeks out of the too hard comparison`() {
        val history = prePlan()
        val generated = plan(history = history, ceiling = 40 * mile)
        val report =
            calendarInjuryReports(
                EventSpans.spans(
                    listOf(
                        CalendarEvent(
                            id = 42,
                            category = "INJURED",
                            date = planStart.toKotlinLocalDate(),
                            lastDate = today.toKotlinLocalDate(),
                            name = "Old injury",
                            planFolderId = null,
                            planWorkoutId = null,
                            trainingAvailability = "NORMAL",
                            externalId = InjuryCalendarReport.activeId("old-report"),
                        ),
                    ),
                ),
            ).single()
        val injuredBasis =
            Analytics.volumeBasis(history, today.toKotlinLocalDate(), unit, listOf(report), emptyList())
        val withReport = input(generated, history, athleteBasis = injuredBasis, reports = listOf(report))

        assertTrue(realignCards(input(generated, history)).isNotEmpty(), "without the report, zero weeks are under-completed")
        assertTrue(realignCards(withReport).isEmpty(), "reported zero weeks say nothing about plan adherence")
    }

    @Test
    fun `AC 23 once today's run is done the card rebuilds from tomorrow`() {
        val (plan, pre) = overreached()
        val history = pre + steady(12.0, planStart, today) + run(today, 3 * mile)

        val card = realignCards(input(plan, history)).single()

        assertEquals(tooHardReason("tomorrow", RISES), card.reason)
        assertEquals(today.plusDays(1), assertNotNull(proposalOf(card).plan).spec.startDate.toJavaLocalDate())
    }

    @Test
    fun `AC 12, R1 a week up to two rises and the rounding tolerance above current volume passes, a tenth of a mile more does not`() {
        val plan = plan(current = 30 * mile, ceiling = 40 * mile)
        val analysed = analysed(plan)
        // Run short of the plan, but over half of it, so only the progression check can fire.
        val history = prePlan(30.0) + followed(analysed, BEHIND, today)
        val week = weekIndexFrom(planStart, today)
        val highest = (week until week + 4).maxOf { training(analysed, it) }
        // With nothing to regain, current volume may rise once and hold four weeks; R1 allows one rise more.
        val edge = highest - 2 * rise - tolerance
        val cards = { current: Double ->
            val basis = ProgressionBasis(currentVolume = current, recentLongestRun = 6 * mile)
            realignCards(input(plan, history, athleteBasis = basis, record = noBuildPeak(plan)))
        }

        assertEquals(emptyList(), cards(edge), "at the edge")
        assertEquals(emptyList(), cards(edge + unitVolume), "within")
        assertEquals(tooHardReason("today", RISES), cards(edge - unitVolume).single().reason, "a unit beyond")
    }

    @Test
    fun `R1 an athlete who ran 85 percent of the plan's completed weeks is not judged by the progression check, 84 percent is`() {
        val plan = plan(current = 30 * mile, ceiling = 40 * mile)
        val analysed = analysed(plan)
        val basis = ProgressionBasis(currentVolume = 15 * mile, recentLongestRun = 6 * mile)
        val cards = { share: Double ->
            realignCards(input(plan, prePlan(30.0) + followed(analysed, share, today), athleteBasis = basis, record = noBuildPeak(plan)))
        }

        assertEquals(emptyList(), cards(KEPT_UP))
        assertEquals(tooHardReason("today", RISES), cards(KEPT_UP - 0.01).single().reason)
    }

    @Test
    fun `AC 13, R2 a remaining week up to the 1_5x past-year cap and the tolerance passes, a unit more does not, no peak no cap`() {
        val plan = plan(goal = PlanGoalInput.Base(20), current = 30 * mile, ceiling = 60 * mile)
        val analysed = analysed(plan)
        val history = prePlan(30.0) + followed(analysed, 1.0, today)
        val week = weekIndexFrom(planStart, today)
        val current = training(analysed, week)
        val highest = (week until analysed.weekCount).maxOf { training(analysed, it) }
        assertTrue(highest > current + 2 * rise + tolerance, "the peak is beyond the next four weeks: $highest")
        val cards = { peakWeek: Double? ->
            val basis = ProgressionBasis(currentVolume = current, recentLongestRun = 6 * mile, peakWeek = peakWeek)
            realignCards(input(plan, history, athleteBasis = basis, record = noBuildPeak(plan)))
        }
        val edge = (highest - tolerance) / NewTerritory.CAP_FACTOR
        assertTrue(edge * NewTerritory.CAP_FACTOR > current, "the cap, not current volume, binds")

        assertEquals(emptyList(), cards(edge), "at the edge")
        assertEquals(tooHardReason("today", PEAK), cards(edge - unitVolume / NewTerritory.CAP_FACTOR).single().reason, "a unit beyond")
        assertEquals(emptyList(), cards(null), "no prior-year peak adds no limit")
    }

    @Test
    fun `R2 a plan generated at its default target never trips the cap while the athlete runs it`() {
        for (goal in listOf(PlanGoalInput.Base(20), race())) {
            val pre = prePlan(30.0)
            val plan = plan(goal = goal, history = pre)
            val analysed = analysed(plan)
            assertNotNull(plan.spec.basis.peakWeek, "the cap applies")
            for (week in 1 until analysed.weekCount) {
                val day = planStart.plusWeeks(week.toLong()).plusDays(3)
                val history = pre + followed(analysed, 1.0, day)

                assertEquals(emptyList(), realignCards(input(plan, history, day)).map { it.reason }, "$goal week $week")
            }
        }
    }

    @Test
    fun `COR-1 a default-target plan run in full is held to the peak it was built under after that peak leaves the 52 weeks`() {
        // 40 mi weeks 52 to 49 weeks before the plan, then 10 mi weeks: the default target regains toward 40 mi.
        val pre = steady(40.0, planStart.minusWeeks(52), planStart.minusWeeks(48)) + steady(10.0, planStart.minusWeeks(48), planStart)
        val plan = plan(goal = PlanGoalInput.Base(16), history = pre)
        val analysed = analysed(plan)
        assertEquals(40 * mile, plan.spec.basis.peakWeek)
        assertEquals(40 * mile, record(plan).buildPeakWeek)
        var agedOut = false
        for (week in 1 until analysed.weekCount) {
            val day = planStart.plusWeeks(week.toLong()).plusDays(3)
            val history = pre + followed(analysed, 1.0, day)
            val todays = Analytics.volumeBasis(history, day.toKotlinLocalDate(), unit, emptyList(), emptyList())
            val remaining = (weekIndexFrom(planStart, day) until analysed.weekCount).maxOf { training(analysed, it) }
            val todaysCap = NewTerritory.cap(assertNotNull(todays.peakWeek), todays.currentVolume ?: 0.0) + tolerance
            agedOut = agedOut || remaining > todaysCap

            assertEquals(emptyList(), realignCards(input(plan, history, day)).map { it.reason }, "week $week")
            // A record from before the peak was stored is never held to one.
            val legacy = record(plan).copy(buildPeakWeek = null)
            assertEquals(emptyList(), realignCards(input(plan, history, day, record = legacy)).map { it.reason }, "legacy, week $week")
        }
        assertTrue(agedOut, "today's 52 weeks alone would cap the plan below its remaining peak")
    }

    @Test
    fun `COR-1 a record from before the build peak was stored skips the peak cap, which a stored one applies`() {
        // Typed to 60 mi over a 30 mi past year, and run in full: only the peak cap can fire.
        val pre = prePlan(30.0)
        val plan = plan(goal = PlanGoalInput.Base(20), history = pre, ceiling = 60 * mile)
        val history = pre + followed(analysed(plan), 1.0, today)

        assertEquals(tooHardReason("today", PEAK), realignCards(input(plan, history)).single().reason)
        assertEquals(emptyList(), realignCards(input(plan, history, record = record(plan).copy(buildPeakWeek = null))))
    }

    @ParameterizedTest
    @ValueSource(doubles = [0.85, 0.9, 0.95])
    fun `R1, AC 24 a generated plan followed a little short of its volume gets no card`(share: Double) {
        val pre = prePlan(PRE_MILES)
        val plans =
            listOf(
                plan(goal = PlanGoalInput.Base(20), history = pre),
                plan(goal = race(), history = pre, downWeekEvery = 3),
            )
        for (plan in plans) {
            val analysed = analysed(plan)
            assertTrue(plan.weeks.maxOf { it.volume } > plan.weeks.first().volume + rise, "the plan rises")
            for (week in 1 until analysed.weekCount) {
                val day = planStart.plusWeeks(week.toLong()).plusDays(3)
                val history = pre + followed(analysed, share, day)

                assertEquals(
                    emptyList(),
                    realignCards(input(plan, history, day)).map { it.reason },
                    "${plan.spec.goal}, $share, week $week",
                )
            }
        }
    }

    @Test
    fun `R1 a generated plan followed at 90 percent for 3 weeks gets no card`() {
        val pre = prePlan(PRE_MILES)
        val plan = plan(history = pre)
        val day = planStart.plusWeeks(3)

        assertEquals(emptyList(), realignCards(input(plan, pre + followed(analysed(plan), 0.9, day), day)))
    }

    @Test
    fun `AC 24 an athlete ahead of a plan within the safe limits gets no card`() {
        val pre = prePlan(PRE_MILES)
        val plan = plan(history = pre)

        assertEquals(emptyList(), realignCards(input(plan, pre + followed(analysed(plan), 1.2, today))))
    }

    @Test
    fun `AC 14 two completed plan weeks each at half their planned volume or less give the card, a tenth of a mile more does not`() {
        val pre = prePlan(PRE_MILES)
        val plan = plan(history = pre)
        val analysed = analysed(plan)
        // Judged by the basis the plan was built from, so only the completed weeks can fire.
        val basis = plan.spec.basis
        val half = followed(analysed, 0.5, today)
        val cards = { history: List<RunActivity> -> realignCards(input(plan, pre + history, athleteBasis = basis)) }
        assertTrue(cards(followed(analysed, 1.0, today)).isEmpty())

        assertEquals(tooHardReason("today", ran(50)), cards(half).single().reason, "both at exactly half")
        // A tenth of a mile more in either week leaves it above half.
        for (week in 0..1) {
            val monday = planStart.plusWeeks(week.toLong())
            val extra = run(monday.plusDays(2), unitVolume).copy(id = "extra$week")
            assertEquals(emptyList(), cards(half + extra), "week $week a unit above half")
        }
        // A single under-completed week is not enough.
        val one = followed(analysed, 1.0, planStart.plusWeeks(1)) + followed(analysed, 0.5, today, from = planStart.plusWeeks(1))
        assertEquals(emptyList(), cards(one), "only the latest week under")
    }

    @Test
    fun `AC 10, 15 a plan with no completed full week, or one with pre-plan or lead-in weeks under half, gets no card`() {
        val (plan, pre) = overreached()
        // Started this Monday: no completed plan week, however far above the athlete.
        val thisWeek = plan(history = pre, current = 30 * mile, ceiling = 40 * mile, start = mondayOnOrBefore(today))
        assertEquals(emptyList(), realignCards(input(thisWeek, pre + steady(12.0, planStart, today))), "no completed week")
        val createdToday = plan(history = pre, current = 30 * mile, ceiling = 40 * mile, start = today)
        assertEquals(emptyList(), realignCards(input(createdToday, pre + steady(12.0, planStart, today))), "created today")

        // Started last Monday, run at half for its one completed week after a light pre-plan week: pre-plan weeks do not count.
        val lastWeek = mondayOnOrBefore(today).minusWeeks(1)
        val sane = prePlan(PRE_MILES)
        val recent = plan(history = sane, start = lastWeek)
        val analysedRecent = analysed(recent)
        val light =
            sane.filter { it.startDateLocal.date.toJavaLocalDate() < lastWeek.minusWeeks(1) } +
                steady(PRE_MILES / 2, lastWeek.minusWeeks(1), lastWeek)
        val history = light + followed(analysedRecent, 0.5, today)
        assertEquals(emptyList(), realignCards(input(recent, history, athleteBasis = recent.spec.basis)), "pre-plan week")

        // Started on the Wednesday two weeks back: its lead-in is no full week, so one completed week again.
        val wednesday = lastWeek.minusWeeks(1).plusDays(2)
        val leadIn = plan(history = sane, start = wednesday)
        val analysedLeadIn = analysed(leadIn)
        assertEquals(1, analysedLeadIn.leadInWeeks)
        val underRun = sane.filter { it.startDateLocal.date.toJavaLocalDate() < wednesday } + followed(analysedLeadIn, 0.5, today)
        assertEquals(emptyList(), realignCards(input(leadIn, underRun, athleteBasis = leadIn.spec.basis)), "lead-in week")
    }

    @Test
    fun `AC 11, 16 current volume counts pre-plan weeks in its four-week mean, and the past-year peak counts pre-plan weeks`() {
        val plan = plan(goal = PlanGoalInput.Base(20), history = prePlan(30.0), ceiling = 60 * mile)
        val analysed = analysed(plan)
        // After one completed plan week, run short, the four-week mean holds three pre-plan weeks.
        val day = planStart.plusWeeks(1).plusDays(3)
        val inPlan = followed(analysed, BEHIND, day)
        val older = steady(30.0, planStart.minusWeeks(PRE_WEEKS), planStart.minusWeeks(3))
        val low = older + steady(10.0, planStart.minusWeeks(3), planStart) + inPlan
        val usual = older + steady(30.0, planStart.minusWeeks(3), planStart) + inPlan
        // A big week 40 weeks back lifts the past-year peak, so the cap holds the plan's later weeks.
        val big = run(planStart.minusWeeks(40), 50 * mile)
        val basis = { history: List<RunActivity> ->
            Analytics.volumeBasis(history, day.toKotlinLocalDate(), unit, emptyList(), emptyList())
        }
        assertTrue(assertNotNull(basis(low + big).currentVolume) < assertNotNull(basis(usual + big).currentVolume))
        assertEquals(50 * mile, basis(usual + big).peakWeek)

        assertEquals(tooHardReason("today", RISES), realignCards(input(plan, low + big, day)).single().reason, "low pre-plan weeks")
        assertEquals(emptyList(), realignCards(input(plan, usual + big, day)), "usual pre-plan weeks")
        // Without that big pre-plan week the past-year peak is 30 mi, whose cap the plan's later weeks pass.
        assertEquals(tooHardReason("today", PEAK), realignCards(input(plan, usual, day)).single().reason, "no big week")
    }

    @Test
    fun `AC 22 a too-hard plan after a layoff gives one card, with the too-hard reason and the layoff's return`() {
        val (plan, pre) = overreached()
        val layoff = DateStretch(today.minusDays(10), today.minusDays(1))
        val history =
            (pre + steady(12.0, planStart, today)).filterNot {
                it.startDateLocal.date in
                    layoff.first..layoff.last
            }

        val card = realignCards(input(plan, history)).single()

        assertEquals(tooHardReason("today", RISES), card.reason)
        val proposal = proposalOf(card)
        assertEquals(layoff, proposal.layoff)
        assertEquals(listOf(RealignOption.REBUILD, RealignOption.SHIFT_LATER), proposal.options)
        assertEquals(RealignOption.REBUILD, proposal.option)
        assertEquals(
            DateStretch(layoff.first, today.toKotlinLocalDate()),
            assertNotNull(proposal.plan).intent.realignedLayoff,
            "it returns from the layoff",
        )
    }

    @Test
    fun `AC 5 a plan shifted later after a layoff is still judged, and gets the card once a shifted week is done`() {
        val (plan, pre) = overreached()
        val layoff = DateStretch(today.minusDays(10), today.minusDays(1))
        val history =
            (pre + steady(12.0, planStart, today)).filterNot {
                it.startDateLocal.date in
                    layoff.first..layoff.last
            }
        val shift = Realigner.propose(input(plan, history), option = RealignOption.SHIFT_LATER)
        val shifted = assertNotNull(shift.shifted)
        // Accepted, then run short of it for two weeks, so its first full week is done.
        val later = today.plusWeeks(2)
        val ran = history + followed(shifted, BEHIND, later, from = today)
        val record = record(plan)
        val accepted =
            input(plan, ran, later, analysed = shifted, intent = shift.intent, basis = shift.basis, record = record)

        val card = realignCards(accepted).single()

        assertEquals(tooHardReason("today", PEAK), card.reason)
        assertEquals(RealignOption.REBUILD, proposalOf(card).option)
    }

    @Test
    fun `COR-5 a plan shifted later for a layoff, then too hard, offers only Rebuild while that layoff's return lasts`() {
        val (plan, pre) = overreached()
        // Two weeks missed, so the shift is exactly two weeks and the shifted plan runs again from today.
        val layoff = DateStretch(today.minusDays(14), today.minusDays(1))
        val history =
            (pre + steady(12.0, planStart, today)).filterNot { it.startDateLocal.date in layoff.first..layoff.last } +
                run(layoff.first.toJavaLocalDate().minusDays(1), 2 * mile)
        val shift = Realigner.propose(input(plan, history), option = RealignOption.SHIFT_LATER)
        val shifted = assertNotNull(shift.shifted)
        // Run short of it until the Tuesday after its first full week, inside the layoff's 14-day return window.
        val later = mondayOnOrBefore(today).plusWeeks(2).plusDays(1)
        val ran = history + followed(shifted, BEHIND, later, from = today)
        val accepted = input(plan, ran, later, analysed = shifted, intent = shift.intent, basis = shift.basis)
        val found = assertNotNull(LayoffRule.layoff(accepted), "the layoff's return window reaches the day")
        assertEquals(layoff.first, found.first)
        assertTrue(shift.intent.realignedAround(found), "the shifted plan was realigned around it: $found")

        val card = realignCards(accepted).single()

        assertEquals(tooHardReason("today", PEAK), card.reason)
        assertEquals(listOf(RealignOption.REBUILD), proposalOf(card).options, "no second shift for the same layoff")
        assertEquals(RealignOption.REBUILD, proposalOf(card).option)
        assertEquals(found, proposalOf(card).layoff, "the rebuild still returns from it")
        // Asked for on request too: the shifted plan starts after the layoff began (user feedback 2026-12-05).
        assertEquals(listOf(RealignOption.REBUILD), Realigner.propose(accepted).options)
    }

    @Test
    fun `COR-2 a too-hard Race plan's rebuild lowers its typed target, keeps its race, and its rebuilt plan run in full gets no card`() {
        // A 10K 24 weeks out typed to 45 mi over a steady 20 mi year, and run in full: its build passes 1.5x the athlete's
        // biggest week, so only the peak cap fires. Rebuilt at the typed target, it would still build past the cap.
        val pre = prePlan(20.0)
        val longRaceDay = planStart.plusWeeks(23).with(DayOfWeek.SATURDAY)
        val plan = plan(goal = PlanGoalInput.Race(longRaceDay.toKotlinLocalDate(), TEN_K_M), history = pre, ceiling = 45 * mile)
        val history = pre + followed(analysed(plan), 1.0, today)
        val card = realignCards(input(plan, history)).single()
        val proposal = proposalOf(card)
        assertTrue(proposal.tooHard)
        val rebuilt = assertNotNull(proposal.plan, "${proposal.failingChecks}")
        val spec = rebuilt.spec

        assertEquals(PlanGoal.Race(longRaceDay.toKotlinLocalDate(), TEN_K_M), spec.goal, "the race distance and date stay")
        val safe = NewTerritory.defaultCeiling(spec, PlanGenerator.safeRampPeak(spec))
        assertEquals(safe, spec.volumeCeiling, 1e-6)
        assertTrue(safe < 45 * mile, "${safe / mile}")
        assertTrue(
            "Target 45.0 mi → ${formatVolume(method, safe)}: the safe default from your current running" in proposal.notes,
            "${proposal.notes}",
        )
        assertTrue(card.writable, "${proposal.failingChecks}")
        // The same race date asked for again on the card keeps the lowered target.
        val again = Realigner.propose(input(plan, history), longRaceDay.toKotlinLocalDate(), tooHard = true)
        assertEquals(safe, assertNotNull(again.plan).spec.volumeCeiling, 1e-6)
        // Realigned outside the too-hard card, the typed target stays.
        assertEquals(45 * mile, assertNotNull(Realigner.propose(input(plan, history)).plan).spec.volumeCeiling, 1e-6)

        // Accepted, then run in full: after its first full week and the ones after, no card returns.
        val record = record(rebuilt)
        val analysedRebuilt = analysed(rebuilt)
        assertEquals(1, analysedRebuilt.leadInWeeks, "today is a Thursday")
        for (weeks in 2L..8L) {
            val day = today.plusWeeks(weeks)
            val ran = history + followed(analysedRebuilt, 1.0, day, from = today)

            assertEquals(emptyList(), realignCards(input(rebuilt, ran, day, record = record)).map { it.reason }, "$weeks weeks on")
        }
    }

    /** A LIMITED span, a holiday capped at 20 minutes a day, over [first] through [last]. */
    private fun limited(
        first: LocalDate,
        last: LocalDate,
    ) = CalendarSpan(SPAN_ID, SpanKind.HOLIDAY, first, last, "Holiday", null, Availability.LIMITED, capSec = 20 * 60)

    @Test
    fun `COR-3 two plan weeks under a limited span run at 40 percent give no card, the same weeks without it do`() {
        val pre = prePlan(PRE_MILES)
        val plan = plan(history = pre)
        val history = pre + followed(analysed(plan), 0.4, today)
        val spans = listOf(limited(planStart, planStart.plusWeeks(2).minusDays(1)))
        val basis = Analytics.volumeBasis(history, today.toKotlinLocalDate(), unit, emptyList(), spans)
        assertEquals(PRE_MILES * mile, assertNotNull(basis.currentVolume), 1e-6, "current volume leaves both weeks out")

        assertEquals(emptyList(), realignCards(input(plan, history, athleteBasis = basis).copy(calendarSpans = spans)))
        assertEquals(tooHardReason("today", ran(40)), realignCards(input(plan, history, athleteBasis = basis)).single().reason, "no span")
    }

    @Test
    fun `COR-3 a limited week run short is left out of the kept-up share, so the progression check skips an athlete keeping up`() {
        val plan = plan(current = 30 * mile, ceiling = 40 * mile)
        val analysed = analysed(plan)
        // Week 0 run in full, week 1 at 40 percent under a limited span.
        val history =
            prePlan(30.0) + followed(analysed, 1.0, planStart.plusWeeks(1)) + followed(analysed, 0.4, today, from = planStart.plusWeeks(1))
        val spans = listOf(limited(planStart.plusWeeks(1).plusDays(1), planStart.plusWeeks(1).plusDays(2)))
        // A current volume the plan's next weeks pass by more than two rises, and no past-year peak.
        val basis = ProgressionBasis(currentVolume = 15 * mile, recentLongestRun = 6 * mile)
        val cards = { spans: List<CalendarSpan> ->
            realignCards(input(plan, history, athleteBasis = basis, record = noBuildPeak(plan)).copy(calendarSpans = spans))
        }

        assertEquals(tooHardReason("today", RISES), cards(emptyList()).single().reason, "70 percent of the two weeks")
        assertEquals(emptyList(), cards(spans), "all of the one week the check reads")
    }

    @Test
    fun `COR-3 under-completed weeks either side of a limited week are not consecutive, so they give no card`() {
        val pre = prePlan(PRE_MILES)
        val plan = plan(history = pre)
        val analysed = analysed(plan)
        // Four completed weeks: the first in full, then three at 40 percent, the third of them under a limited span.
        val day = planStart.plusWeeks(4).plusDays(3)
        val history = pre + followed(analysed, 1.0, planStart.plusWeeks(1)) + followed(analysed, 0.4, day, from = planStart.plusWeeks(1))
        val third = planStart.plusWeeks(2)
        val spans = listOf(limited(third.plusDays(2), third.plusDays(3)))
        // Judged by the basis the plan was built from, so only the completed weeks can fire.
        val cards = { spans: List<CalendarSpan> ->
            realignCards(input(plan, history, day, athleteBasis = plan.spec.basis).copy(calendarSpans = spans))
        }

        assertEquals(tooHardReason("today", ran(40)), cards(emptyList()).single().reason, "the latest two weeks are under")
        assertEquals(emptyList(), cards(spans), "weeks 1 and 3 are the latest the check reads")
    }

    @Test
    fun `COR-3 a week the plan was built around time away is left out of the under-completed weeks`() {
        val pre = prePlan(PRE_MILES)
        val plan = plan(history = pre)
        val analysed = analysed(plan)
        // Week 0 run at 40 percent, then away all of week 1, which the plan's intent records.
        val away = DateStretch(planStart.plusWeeks(1), planStart.plusWeeks(2).minusDays(1))
        val history = pre + followed(analysed, 0.4, planStart.plusWeeks(1))
        val cards = { intent: PlanIntent -> realignCards(input(plan, history, athleteBasis = plan.spec.basis, intent = intent)) }

        assertEquals(tooHardReason("today", ran(20)), cards(plan.intent).single().reason, "not recorded: two weeks under")
        assertEquals(emptyList(), cards(plan.intent.copy(awayStretches = listOf(away))), "recorded: one week left")
    }

    @Test
    fun `COR-3 two weeks off sick under a calendar span give the layoff's card, not the too-hard one`() {
        val pre = prePlan(PRE_MILES)
        val plan = plan(history = pre)
        val analysed = analysed(plan)
        // Sick from Tuesday of week 0 through Sunday of week 1, so both weeks are run under half, then back on the plan.
        val sick = DateStretch(planStart.plusDays(1), planStart.plusWeeks(2).minusDays(1))
        val history =
            pre + followed(analysed, 1.0, sick.first.toJavaLocalDate()) +
                followed(analysed, 1.0, today, from = sick.last.toJavaLocalDate().plusDays(1))
        val spans = listOf(CalendarSpan(SPAN_ID, SpanKind.SICK, sick.first.toJavaLocalDate(), sick.last.toJavaLocalDate(), "Flu", null))
        val input =
            input(
                plan,
                history,
                athleteBasis = Analytics.volumeBasis(history, today.toKotlinLocalDate(), unit, emptyList(), spans),
            ).copy(calendarSpans = spans)

        val card = realignCards(input).single()

        assertTrue(card.reason.startsWith("Realign the plan after "), card.reason)
        assertEquals(sick.last, assertNotNull(proposalOf(card).layoff).last)
    }

    @Test
    fun `TEST-1 a completed week the plan leaves empty, run at nothing, does not make two under-completed weeks`() {
        val pre = prePlan(PRE_MILES)
        val plan = plan(history = pre)
        // Week 1's workouts were deleted from the calendar: it plans nothing, and nothing was run.
        val emptied =
            WorkoutClassifier.classify(
                plan.previewFolder,
                plan.written().filterNot { it.day in 7..13 },
                method,
                plan.spec.raceDate,
                requestedStartDate = plan.spec.startDate,
            )
        assertEquals(0.0, emptied.weekVolume(1))
        val history = pre + followed(emptied, 0.4, today)
        // The empty week is a week missed, so a layoff's card may show; only the too-hard reason is in question.
        val tooHard = { analysed: AnalysedPlan ->
            realignCards(input(plan, history, athleteBasis = plan.spec.basis, analysed = analysed)).filter {
                it.reason.startsWith("This plan is above your recent running: you ran about")
            }
        }

        assertEquals(emptyList(), tooHard(emptied))
        // The same run against the full plan is two weeks under.
        assertEquals(1, tooHard(analysed(plan)).size)
    }

    @Test
    fun `COR-4 a rejected too-hard card still leaves a later layoff its own Realign card`() {
        val (plan, pre) = overreached()
        val rejected = realignCards(input(plan, pre + steady(12.0, planStart, today))).single()
        assertEquals(tooHardReason("today", RISES), rejected.reason)
        // Then ten days missed.
        val later = today.plusWeeks(1)
        val layoff = DateStretch(later.minusDays(10), later.minusDays(1))
        val history =
            (pre + steady(12.0, planStart, later)).filterNot {
                it.startDateLocal.date in
                    layoff.first..layoff.last
            }
        val input = input(plan, history, later).copy(rejectedFingerprints = setOf(rejected.fingerprint))

        val card = realignCards(input).single()

        assertEquals(
            "Realign the plan after 10 missed days (${formatShortDate(
                layoff.first.toJavaLocalDate(),
            )} to ${formatShortDate(layoff.last.toJavaLocalDate())}): " +
                "it is rebuilt from today from your " +
                "current fitness, returning first with easy running.",
            card.reason,
        )
        assertEquals(Realigner.fingerprint(layoff), card.fingerprint)
        assertEquals(tooHardReason("today", RISES), realignCards(input.copy(rejectedFingerprints = emptySet())).single().reason)
    }

    @Test
    fun `user feedback 2026-12-05 a rejected too-hard card leaves no layoff card for a layoff the plan was built after`() {
        val (plan, pre) = overreached()
        val rejected = realignCards(input(plan, pre + steady(12.0, planStart, today))).single()
        val later = today.plusWeeks(1)
        val layoff = DateStretch(later.minusDays(10), later.minusDays(3))
        val history =
            (pre + steady(12.0, planStart, later)).filterNot {
                it.startDateLocal.date in
                    layoff.first..layoff.last
            }
        val built = { day: LocalDate ->
            input(
                plan,
                history,
                later,
                intent = plan.intent.copy(builtOn = day.toKotlinLocalDate()),
            ).copy(rejectedFingerprints = setOf(rejected.fingerprint))
        }

        assertEquals(emptyList(), realignCards(built(layoff.last.toJavaLocalDate().plusDays(1))), "built after the layoff")
        assertEquals(
            Realigner.fingerprint(layoff),
            realignCards(built(layoff.last.toJavaLocalDate())).single().fingerprint,
            "built on its last day",
        )
    }

    @Test
    fun `AC 6, 7, 8 only the applied plan built here for the athlete, of type Race, Base or Maintenance, is judged`() {
        val (plan, pre) = overreached()
        val history = pre + steady(12.0, planStart, today)
        val record = record(plan)
        assertEquals(1, realignCards(input(plan, history)).size, "eligible")

        assertEquals(emptyList(), realignCards(input(plan, history, record = record.copy(origin = PlanOrigin.EXTERNAL))), "external")
        assertEquals(emptyList(), realignCards(input(plan, history, applied = false)), "not applied")
        assertEquals(emptyList(), realignCards(input(plan, history, athlete = "i900072")), "another athlete's")
        assertEquals(emptyList(), realignCards(input(plan, history, record = record.copy(planType = PlanType.POST_RACE.name))), "post-race")
    }

    @Test
    fun `AC 9 an active injury report suppresses the card`() {
        val (plan, pre) = overreached()
        val reports = listOf(InjuryReport(today.minusDays(1), "sore shin", resolvedOn = null))

        val cards = RulesEngine.analyse(input(plan, pre + steady(12.0, planStart, today), reports = reports))

        assertTrue(cards.isNotEmpty())
        assertTrue(cards.none { it.ruleId == RuleIds.REALIGN }, "${cards.map { it.ruleId }}")
    }

    @Test
    fun `AC 18, 19, 25, R3 the Base rebuild lowers the raised target, and its plan gets no card that day, the next or a week on`() {
        // The athlete raised the target to 60 mi; the default holds it to 1.5x their 30 mi past-year peak.
        val pre = prePlan(30.0)
        val plan = plan(goal = PlanGoalInput.Base(20), history = pre, ceiling = 60 * mile)
        val history = pre + followed(analysed(plan), 1.0, today)
        val card = realignCards(input(plan, history)).single()
        val proposal = proposalOf(card)
        val rebuilt = assertNotNull(proposal.plan)
        val spec = rebuilt.spec
        val safe = NewTerritory.defaultCeiling(spec, PlanGenerator.safeRampPeak(spec))
        assertEquals(safe, spec.volumeCeiling, 1e-6)
        assertTrue(safe <= 1.5 * 30 * mile + 1e-6, "${safe / mile}")
        assertTrue(
            "Target 60.0 mi → ${formatVolume(method, safe)}: the safe default from your current running" in proposal.notes,
            "${proposal.notes}",
        )
        assertTrue(card.writable)

        val record = record(rebuilt)
        val after = { day: LocalDate, ran: List<RunActivity> -> realignCards(input(rebuilt, ran, day, record = record)) }
        assertEquals(emptyList(), after(today, history), "the same day")
        assertEquals(emptyList(), after(today.plusDays(1), history), "the next day, no new runs")
        val weekOn = today.plusWeeks(2)
        assertEquals(emptyList(), after(weekOn, history + followed(analysed(rebuilt), 1.0, weekOn, from = today)), "run as rebuilt")
    }

    @Test
    fun `AC 21, 26 a too-hard Race plan's card keeps its race, and one too close to rebuild is not writable`() {
        val history = prePlan(12.0)
        val race = raceDay
        // Overreached as [overreached] is, so too hard for the progression.
        val plan = plan(goal = race(), history = history, current = 30 * mile, ceiling = 40 * mile)
        val ran = history + steady(12.0, planStart, today)

        val card = realignCards(input(plan, ran)).single()

        assertEquals(tooHardReason("today", RISES), card.reason)
        val goal = assertNotNull(proposalOf(card).plan).spec.goal
        assertEquals(PlanGoal.Race(race.toKotlinLocalDate(), TEN_K_M), goal)
        assertTrue(card.writable)

        // Four weeks before race day the rebuild is too close to build: the card shows, but cannot be accepted.
        val close = race.minusWeeks(4)
        val late = history + steady(12.0, planStart, close)
        val tooClose = realignCards(input(plan, late, close)).single()
        // By then the plan's weeks have risen past the athlete's, who ran under half of the last two.
        assertEquals(tooHardReason("today", ran(30)), tooClose.reason)
        assertFalse(proposalOf(tooClose).acceptable)
        assertFalse(tooClose.writable)
        // Why the plan is too hard leads the notes (QA-12).
        assertEquals(listOf("You ran about 30% of the last two weeks' plan.", Realigner.TOO_CLOSE), proposalOf(tooClose).notes)
    }

    @Test
    fun `AC 27 analysing a plan that meets no trigger leaves its workouts as they were`() {
        val pre = prePlan(PRE_MILES)
        val plan = plan(history = pre)
        val input = input(plan, pre + followed(analysed(plan), 1.0, today))
        val analysed = assertNotNull(input.plan)
        // Each workout's id, date, name, text and steps, copied out before the analysis reads them.
        val snapshot = { p: AnalysedPlan ->
            p.workouts.map { "${it.workout.id} ${it.date} ${it.workout.name}\n${it.workout.description}\n${it.workout.doc}" }
        }
        val before = snapshot(analysed)

        val suggestions = RulesEngine.analyse(input)

        assertTrue(suggestions.none { it.ruleId == RuleIds.REALIGN })
        assertEquals(before, snapshot(analysed), "the analysed workouts")
        assertEquals(snapshot(analysed(plan)), snapshot(analysed), "as a fresh read of the plan")
    }

    @Test
    fun `R4 a rejected too-hard card stays away for that plan`() {
        val (plan, pre) = overreached()
        val input = input(plan, pre + steady(12.0, planStart, today))
        val card = realignCards(input).single()

        assertEquals(emptyList(), realignCards(input.copy(rejectedFingerprints = setOf(card.fingerprint))))
        assertEquals(
            card.fingerprint,
            realignCards(input(plan, pre + steady(12.0, planStart, today), today.plusDays(1))).single().fingerprint,
        )
    }

    private companion object {
        const val RISES = "the plan rises faster than your recent running."
        const val PEAK = "the plan's peak is more than 1.5 times your biggest week of the past year."

        const val RUNS = 5
        const val BASE_WEEKS = 12
        const val PRE_WEEKS = 10L
        const val PRE_MILES = 20.0

        // Short of the plan, but above half of it.
        const val BEHIND = 0.7

        // The share of the plan R1 counts as keeping up.
        const val KEPT_UP = 0.85
        const val FOLDER_ID = 611L
        const val SPAN_ID = 71L
        const val OWNER = "i900071"
    }
}
