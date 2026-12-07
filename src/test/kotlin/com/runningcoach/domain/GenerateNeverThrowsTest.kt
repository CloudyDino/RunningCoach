package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** An Ok request always generates (SPEC AC 48, decision 4): time away and limited days never make a plan throw. */
class GenerateNeverThrowsTest {
    @Test
    fun `a 7-run 70 min Singles week with Friday to Monday away keeps every run at the minimum and generates (AC 40, 48)`() {
        val method = SinglesMethod()
        val minutes = 70 * SECONDS_PER_MINUTE.toDouble()
        val request =
            PlanFixtures.request(
                method,
                runsPerWeek = 7,
                currentVolume = minutes,
                ceiling = minutes,
                availability = PlanFixtures.away(LocalDate.of(2027, 4, 2)..LocalDate.of(2027, 4, 5)),
            )
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec

        assertEquals(LocalDate.of(2027, 3, 8), spec.startDate.toJavaLocalDate())
        val plan = PlanGenerator.generate(spec)
        plan.workouts.filter { it.kind == WorkoutKind.EASY || it.kind == WorkoutKind.LONG }.forEach {
            assertTrue(PlanFixtures.leaves(it).first().volume(method.volumeUnit) >= method.easyRunMinimum - EPSILON, "AC 39 $it")
        }
        assertTrue(plan.workouts.none { it.date.toJavaLocalDate() in LocalDate.of(2027, 4, 2)..LocalDate.of(2027, 4, 5) }, "AC 25")
    }

    @Test
    fun `a limited weekday that leaves no ceiling fitting the plan is a validation result, not a throw (AC 48, 233)`() {
        // Tuesday's and Thursday's 36 min caps leave a 3-run week one uncapped run, the long run, which the long-run share
        // holds to about 10 mi a week with them, under the marathon itself, which counts toward the ceiling as it is no
        // longer than the athlete's 53 mi week: no ceiling up to that safe-ramp peak holds race week, nor does the 25 mi
        // asked for. Without the caps a ceiling a little above the marathon fits. (One capped day no longer does: a week
        // of two uncapped runs splits evenly, per the batch D share ruling.)
        val request =
            PlanFixtures
                .request(
                    DanielsMethod(),
                    runsPerWeek = 3,
                    raceDistanceM = MARATHON_M,
                    ceiling = 25 * METERS_PER_MILE,
                    currentVolume = 53 * METERS_PER_MILE,
                    downWeekEvery = 3,
                    limitedWeekdays = mapOf(DayOfWeek.TUESDAY to 36 * SECONDS_PER_MINUTE, DayOfWeek.THURSDAY to 36 * SECONDS_PER_MINUTE),
                ).copy(
                    goal = PlanGoalInput.Race(LocalDate.of(2027, 6, 19).toKotlinLocalDate(), MARATHON_M),
                    startDate = LocalDate.of(2027, 3, 14).toKotlinLocalDate(),
                )

        assertIs<PlanValidation.Invalid>(PlanRequestValidator.validate(request.copy(limitedWeekdays = emptyMap())))
        assertEquals(PlanValidation.Blocked(PlanRequestValidator.NO_FITTING_CEILING_MESSAGE), PlanRequestValidator.validate(request))
    }

    @Test
    fun `a Base hill week its sprints would take past the long-run share carries none (AC 39, 115)`() {
        val request =
            PlanFixtures
                .request(
                    DanielsMethod(),
                    runsPerWeek = 3,
                    currentVolume = 55 * METERS_PER_MILE,
                    ceiling = 55 * METERS_PER_MILE,
                    planType = PlanType.BASE,
                    baseWeeks = 8,
                    limitedWeekdays = mapOf(DayOfWeek.TUESDAY to 19 * SECONDS_PER_MINUTE),
                )
        val plan = PlanFixtures.generate(request)

        for (week in plan.weeks) {
            val runs = plan.workouts.filter { it.weekIndex == week.index }
            val long = runs.singleOrNull { it.kind == WorkoutKind.LONG } ?: continue
            // The capped Tuesday run counts as a run fewer (the share ruling of batch D).
            val capped = runs.count { it.kind == WorkoutKind.EASY && it.date.toJavaLocalDate().dayOfWeek == DayOfWeek.TUESDAY }
            assertTrue(plan.spec.method.longRunPassesShare(long.volume, runs.map { it.volume }, capped), "AC 39 week ${week.index} $runs")
        }
        PlanFixtures.assertIntentHolds(plan)
    }

    /**
     * [SAMPLES] Ok requests drawn from a fixed seed, weighted to low volumes and many runs (Singles 5–7 runs at 60–200 min
     * among them): every plan type, start weekday, away stretches of 1–35 days, dated limited spans and limited weekdays
     * with caps from under the minimum to an hour. Each generates without throwing.
     */
    @Test
    fun `every sampled Ok request with time away and limited days generates`() {
        val random = Random(SEED)
        val failures = mutableListOf<String>()
        var ok = 0
        var drawn = 0
        while (ok < SAMPLES) {
            check(drawn++ < MAX_DRAWS) { "Only $ok Ok requests in $drawn draws" }
            val request = sample(random)
            if (!fitsWithoutAvailability(request)) continue
            val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request), "AC 48 $request").spec
            ok++
            runCatching { PlanGenerator.generate(spec) }.onFailure { failures += "${it.message}: ${describe(request)}" }
        }
        assertEquals(emptyList(), failures.take(MAX_REPORTED), "${failures.size} of $ok Ok requests threw")
    }

    private fun sample(random: Random): PlanRequest {
        val method = if (random.nextBoolean()) DanielsMethod() else SinglesMethod()
        val lowSingles = method.id == MethodId.SINGLES && random.nextInt(3) == 0
        val runs = if (lowSingles) random.nextInt(5, 8) else random.nextInt(3, 8)
        val current =
            when {
                lowSingles -> random.nextInt(60, 201) * SECONDS_PER_MINUTE.toDouble()
                method.volumeUnit == VolumeUnit.DISTANCE_M -> random.nextInt(5, 61) * METERS_PER_MILE
                else -> random.nextInt(60, 421) * SECONDS_PER_MINUTE.toDouble()
            }
        val type = PlanType.entries[random.nextInt(PlanType.entries.size)]
        val weeks = random.nextInt(6, 21)
        val start = PlanFixtures.START.with(TemporalAdjusters.nextOrSame(DayOfWeek.entries[random.nextInt(DayOfWeek.entries.size)]))
        val base =
            if (type == PlanType.POST_RACE) {
                PlanFixtures.postRaceRequest(method, RACES[random.nextInt(RACES.size)], start = start, runsPerWeek = runs)
            } else {
                PlanFixtures
                    .request(
                        method,
                        weeks = weeks,
                        runsPerWeek = runs,
                        raceDistanceM = RACES[random.nextInt(RACES.size)],
                        currentVolume = current,
                        ceiling = if (random.nextBoolean()) current else PlanFixtures.GENEROUS_CEILING,
                        downWeekEvery = listOf<Int?>(3, 4, 5, null)[random.nextInt(4)],
                        planType = type,
                        baseWeeks = weeks.takeIf { type == PlanType.BASE },
                    ).copy(startDate = start.toKotlinLocalDate())
            }
        val days = mutableMapOf<LocalDate, DayAvailability>()
        repeat(random.nextInt(0, 3)) {
            val first = PlanFixtures.START.plusDays(random.nextLong(0, weeks * 7L))
            val length = random.nextLong(1, 36)
            val limited = random.nextInt(4) == 0
            val day = if (limited) DayAvailability(Availability.LIMITED, cap(random)) else DayAvailability(Availability.UNAVAILABLE)
            generateSequence(first) { it.plusDays(1) }.take(length.toInt()).forEach { days[it] = day }
        }
        val limitedWeekdays =
            (0 until random.nextInt(0, 3))
                .associate { DayOfWeek.entries[random.nextInt(DayOfWeek.entries.size)] to cap(random) }
                .filterKeys { it.name != base.longRunDay.name }
        return base.copy(
            availability = PlanAvailability(days.mapKeys { it.key.toKotlinLocalDate() }),
            limitedWeekdays = limitedWeekdays.mapKeys { kotlinx.datetime.DayOfWeek.valueOf(it.key.name) },
        )
    }

    /** [request]'s sampled fields, its availability as runs of equal days. */
    private fun describe(request: PlanRequest): String {
        val spans =
            request.availability.days
                .mapKeys { it.key.toJavaLocalDate() }
                .entries
                .sortedBy { it.key }
                .fold(mutableListOf<Triple<LocalDate, LocalDate, DayAvailability>>()) { runs, (date, day) ->
                    val last = runs.lastOrNull()
                    if (last != null && last.second.plusDays(1) == date && last.third == day) {
                        runs[runs.lastIndex] = Triple(last.first, date, day)
                    } else {
                        runs += Triple(date, date, day)
                    }
                    runs
                }.map { (first, last, day) -> "$first..$last ${day.availability} ${day.capSec}" }
        return "${request.method.id} ${request.goal.type} runs=${request.runsPerWeek} current=${request.basis.currentVolume} " +
            "ceiling=${request.volumeCeiling} goal=${request.goal} " +
            "start=${request.startDate} down=${request.downWeekEvery} away=$spans " +
            "weekdays=${request.limitedWeekdays}"
    }

    /** A cap in seconds from under both methods' minimum to an hour, or none. */
    private fun cap(random: Random): Int? = if (random.nextInt(4) == 0) null else random.nextInt(5, 61) * SECONDS_PER_MINUTE

    /**
     * Whether [request] fits its ceiling without its time away and dated limited days, as validation judges it (AC 48),
     * asked without the validator's minimum-ceiling scan so that a request that does not fit costs little.
     */
    private fun fitsWithoutAvailability(request: PlanRequest): Boolean {
        val unheld = request.copy(availability = PlanAvailability.NONE)
        // A Post-race plan has no ceiling: V_race bounds it.
        val ceiling = request.volumeCeiling ?: return PlanRequestValidator.validate(unheld) is PlanValidation.Ok
        val spec = (PlanRequestValidator.validate(unheld.copy(volumeCeiling = PlanFixtures.GENEROUS_CEILING)) as? PlanValidation.Ok)?.spec
        return spec != null && PlanGenerator.fitsAt(spec, ceiling)
    }

    companion object {
        private const val EPSILON = 1e-6
        private const val SEED = 20261203L
        private const val SAMPLES = 4000
        private const val MAX_DRAWS = 40_000
        private const val MAX_REPORTED = 10
        private val RACES = listOf(FIVE_K_M, TEN_K_M, HALF_MARATHON_M, MARATHON_M)
    }
}
