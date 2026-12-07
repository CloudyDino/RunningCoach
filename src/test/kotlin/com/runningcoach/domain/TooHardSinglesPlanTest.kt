package com.runningcoach.domain

import com.runningcoach.app.DtoMapping
import com.runningcoach.app.realignInput
import com.runningcoach.app.revisable
import com.runningcoach.data.PlanRecord
import com.runningcoach.testing.PlanFixtures
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinLocalDateTime
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The too-hard Realign card on a time-based Singles plan (too-hard SPEC AC 12–14, TEST-2): synthetic Base plans from
 * Monday 15 Feb 2027, five runs a week, judged in seconds with a minute's rounding unit and the Singles time step;
 * analysed on Thursday 4 Mar, after two completed plan weeks.
 */
class TooHardSinglesPlanTest {
    private val method = SinglesMethod()
    private val unit = VolumeUnit.TIME_SEC
    private val planStart = LocalDate.of(2027, 2, 15)
    private val today = planStart.plusWeeks(2).plusDays(3)
    private val minute = 60.0
    private val tolerance = ProgressionRule.roundingTolerance(unit)
    private val unitVolume = ProgressionRule.roundingUnit(unit, DistanceUnit.MI)
    private val preRunDays = listOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.THURSDAY, DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)

    /** A run of [seconds], at 10:00/mi. */
    private fun run(
        date: LocalDate,
        seconds: Double,
        id: String = "a$date",
    ) = RunActivity(
        id,
        date.atTime(7, 0).toKotlinLocalDateTime(),
        "Run",
        seconds / 600 * METERS_PER_MILE,
        seconds.toInt(),
        null,
        false,
        null,
    )

    /** Ten steady weeks of [minutes] a week over five runs before the plan's start. */
    private fun prePlan(minutes: Double): List<RunActivity> =
        generateSequence(planStart.minusWeeks(10)) { it.plusWeeks(1) }
            .takeWhile { it < planStart }
            .flatMap { monday -> preRunDays.map { monday.with(it) } }
            .map { run(it, minutes * minute / RUNS) }
            .toList()

    /** [plan]'s workouts run at [share] of their time on their days before [until]. */
    private fun followed(
        plan: AnalysedPlan,
        share: Double,
        until: LocalDate,
    ): List<RunActivity> =
        plan.workouts.filter { it.date < until.toKotlinLocalDate() }.map {
            run(
                it.date.toJavaLocalDate(),
                it.volume * share,
            )
        }

    private fun analysed(plan: GeneratedPlan): AnalysedPlan =
        WorkoutClassifier.classify(
            plan.previewFolder,
            plan.written(),
            method,
            null,
            requestedStartDate = plan.spec.startDate,
        )

    /** A Base plan for an athlete with [history], from their basis then or a typed [current] volume, to [ceiling] or the default. */
    private fun plan(
        history: List<RunActivity>,
        current: Double? = null,
        ceiling: Double? = null,
        weeks: Int = 12,
    ): GeneratedPlan {
        val built = Analytics.volumeBasis(history, planStart.toKotlinLocalDate(), unit, emptyList(), emptyList())
        val basis = current?.let { built.copy(currentVolume = it, currentVolumeEdited = true) } ?: built
        val request =
            PlanFixtures
                .request(method, runsPerWeek = RUNS)
                .copy(
                    goal = PlanGoalInput.Base(weeks),
                    today = planStart.minusDays(3).toKotlinLocalDate(),
                    startDate = planStart.toKotlinLocalDate(),
                    basis = basis,
                )
        return PlanFixtures.generate(request.copy(volumeCeiling = ceiling ?: PlanRequestValidator.defaultCeiling(request)))
    }

    private fun input(
        plan: GeneratedPlan,
        history: List<RunActivity>,
        athleteBasis: ProgressionBasis,
        record: PlanRecord = DtoMapping.planRecord(plan, FOLDER_ID, OWNER, OWNER),
    ): AnalysisInput =
        AnalysisInput(
            today = today.toKotlinLocalDate(),
            plan = analysed(plan),
            methodKnown = true,
            runsPerWeek = RUNS,
            volumeCeiling = plan.spec.volumeCeiling,
            activities = history,
            activitiesFrom = today.minusWeeks(LOOKBACK_WEEKS.toLong()).toKotlinLocalDate(),
            wellness = emptyList(),
            injuryReports = emptyList(),
            anchorVdot = null,
            thresholdPaceSetting = null,
            raceDate = null,
            completedWorkouts = emptyList(),
            rejectedFingerprints = emptySet(),
            athleteBasis = athleteBasis,
            planBasis = plan.spec.basis,
            anchor = PlanFixtures.FIVE_K_ANCHOR,
            planIntent = plan.intent,
            revisable = revisable(record, true, OWNER, OWNER),
            realignInput = realignInput(record, true, OWNER, OWNER),
        )

    private fun reasons(input: AnalysisInput): List<String> =
        RulesEngine.analyse(input).filter { it.ruleId == RuleIds.REALIGN }.map { it.reason }

    /** The too-hard card's reason for [why] (QA-12). */
    private fun tooHard(why: String) = listOf("This plan is above your recent running: $why Rebuild from today.")

    /** Week [i] of [plan] with its races left out. */
    private fun training(
        plan: AnalysedPlan,
        i: Int,
    ): Double = plan.week(i).filter { it.kind != WorkoutKind.RACE }.sumOf { it.volume }

    @Test
    fun `AC 12, R1 a Singles week up to two time rises and 2 minutes above current volume passes, a minute more does not`() {
        val plan = plan(prePlan(300.0), current = 300 * minute, ceiling = 400 * minute)
        val analysed = analysed(plan)
        // Run short of the plan, but over half of it, so only the progression check can fire.
        val history = prePlan(300.0) + followed(analysed, BEHIND, today)
        val step = ProgressionRule.perSessionStep(unit, analysed.paces[Zone.E]?.fastSecPerMi)
        assertTrue(step >= 5 * minute && step % minute == 0.0, "a whole-minute time step: $step")
        val rise = ProgressionRule.buildRise(RUNS, step)
        val week = weekIndexFrom(planStart, today)
        val highest = (week until week + 4).maxOf { training(analysed, it) }
        val edge = highest - 2 * rise - tolerance
        // No past-year peak, so the cap adds nothing.
        val record = DtoMapping.planRecord(plan, FOLDER_ID, OWNER, OWNER).copy(buildPeakWeek = 0.0)
        val cards = { current: Double -> reasons(input(plan, history, ProgressionBasis(currentVolume = current), record)) }

        assertEquals(emptyList(), cards(edge), "at the edge")
        assertEquals(emptyList(), cards(edge + unitVolume), "within")
        assertEquals(tooHard("the plan rises faster than your recent running."), cards(edge - unitVolume), "a minute beyond")
    }

    @Test
    fun `AC 13 a Singles plan's remaining peak up to 1_5x the past-year peak and 2 minutes passes, a minute more does not`() {
        val plan = plan(prePlan(300.0), current = 300 * minute, ceiling = 600 * minute, weeks = 20)
        val analysed = analysed(plan)
        val history = prePlan(300.0) + followed(analysed, 1.0, today)
        val current = training(analysed, weekIndexFrom(planStart, today))
        val highest = (weekIndexFrom(planStart, today) until analysed.weekCount).maxOf { training(analysed, it) }
        val edge = (highest - tolerance) / NewTerritory.CAP_FACTOR
        assertTrue(edge * NewTerritory.CAP_FACTOR > current, "the cap, not current volume, binds")
        val record = DtoMapping.planRecord(plan, FOLDER_ID, OWNER, OWNER).copy(buildPeakWeek = 0.0)
        val cards = { peak: Double -> reasons(input(plan, history, ProgressionBasis(currentVolume = current, peakWeek = peak), record)) }

        assertEquals(emptyList(), cards(edge), "at the edge")
        assertEquals(
            tooHard("the plan's peak is more than 1.5 times your biggest week of the past year."),
            cards(edge - unitVolume / NewTerritory.CAP_FACTOR),
            "a minute beyond",
        )
    }

    @Test
    fun `AC 14 two Singles weeks at half their planned time give the card, a minute more in either does not`() {
        val pre = prePlan(200.0)
        val plan = plan(pre)
        val analysed = analysed(plan)
        val half = followed(analysed, 0.5, today)
        val cards = { history: List<RunActivity> -> reasons(input(plan, pre + history, plan.spec.basis)) }
        assertNotNull(plan.spec.basis.currentVolume)
        assertEquals(emptyList(), cards(followed(analysed, 1.0, today)), "run in full")

        assertEquals(tooHard("you ran about 50% of the last two weeks' plan."), cards(half), "both at half")
        for (week in 0..1) {
            val extra = run(planStart.plusWeeks(week.toLong()).plusDays(2), unitVolume, id = "extra$week")
            assertEquals(emptyList(), cards(half + extra), "week $week a minute above half")
        }
    }

    private companion object {
        const val RUNS = 5
        const val BEHIND = 0.7
        const val FOLDER_ID = 612L
        const val OWNER = "i900071"
    }
}
