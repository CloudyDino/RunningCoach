package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PlanFixtures.TODAY
import com.runningcoach.testing.withBasis
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlanRequestValidatorTest {
    private val daniels = DanielsMethod()

    private fun errors(request: PlanRequest): List<ValidationError> =
        assertIs<PlanValidation.Invalid>(PlanRequestValidator.validate(request)).errors

    @Test
    fun `no anchor blocks generation and asks for a hard effort or race result (AC 43)`() {
        val result = PlanRequestValidator.validate(PlanFixtures.request(daniels, anchor = null))

        val message = assertIs<PlanValidation.Blocked>(result).message
        assertTrue("hard effort" in message && "race result" in message, message)
    }

    @ParameterizedTest(name = "{0} runs")
    @ValueSource(ints = [2, 8])
    fun `runs per week outside 3 to 7 is rejected on runsPerWeek (AC 52)`(runs: Int) {
        val errors = errors(PlanFixtures.request(daniels, runsPerWeek = runs))

        assertEquals(listOf(PlanRequestValidator.FIELD_RUNS_PER_WEEK), errors.map { it.field })
    }

    @ParameterizedTest(name = "{0} weeks")
    @ValueSource(ints = [5, 31])
    fun `a plan length outside 6 to 30 weeks is rejected on raceDate (AC 53)`(weeks: Int) {
        val errors = errors(PlanFixtures.request(daniels, weeks = weeks))

        assertEquals(listOf(PlanRequestValidator.FIELD_RACE_DATE), errors.map { it.field })
    }

    @ParameterizedTest(name = "{0} weeks")
    @ValueSource(ints = [6, 30])
    fun `plan lengths of 6 and 30 weeks are accepted (AC 53)`(weeks: Int) {
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(PlanFixtures.request(daniels, weeks = weeks))).spec

        assertEquals(weeks, spec.weeks)
    }

    @Test
    fun `plan length counts weeks from the start Monday through the race week`() {
        val monday = LocalDate.of(2027, 3, 8)

        assertEquals(1, PlanRequestValidator.planWeeks(monday, monday.plusDays(6)))
        assertEquals(2, PlanRequestValidator.planWeeks(monday, monday.plusDays(7)))
    }

    @Test
    fun `more runs than available weekdays names both numbers (AC 54)`() {
        val unavailable = setOf(DayOfWeek.MONDAY, DayOfWeek.FRIDAY)

        val errors = errors(PlanFixtures.request(daniels, runsPerWeek = 6, unavailableDays = unavailable))

        val error = errors.single()
        assertEquals(PlanRequestValidator.FIELD_RUNS_PER_WEEK, error.field)
        assertTrue("6" in error.message && "5" in error.message, error.message)
    }

    @Test
    fun `the default start is the first Monday strictly after today (AC 152)`() {
        val wednesday = LocalDate.of(2027, 3, 3)
        val monday = LocalDate.of(2027, 3, 8)

        assertEquals(monday, PlanRequestValidator.defaultStartDate(wednesday))
        assertEquals(monday.plusWeeks(1), PlanRequestValidator.defaultStartDate(monday))
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(PlanFixtures.request(daniels))).spec
        assertEquals(PlanRequestValidator.defaultStartDate(TODAY), spec.startDate.toJavaLocalDate())
    }

    @Test
    fun `a chosen Monday not before today is accepted (AC 152)`() {
        val monday = LocalDate.of(2027, 3, 8)
        val request = PlanFixtures.request(daniels).copy(startDate = monday.toKotlinLocalDate(), today = monday.toKotlinLocalDate())

        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec

        assertEquals(monday, spec.startDate.toJavaLocalDate())
    }

    @Test
    fun `a past start is rejected on startDate (AC 152)`() {
        val past = errors(PlanFixtures.request(daniels).copy(startDate = LocalDate.of(2027, 3, 1).toKotlinLocalDate()))

        assertEquals(listOf(PlanRequestValidator.FIELD_START_DATE), past.map { it.field })
    }

    @Test
    fun `a Wednesday start validates and keeps its date, its weeks counted from the Monday before it (AC 139)`() {
        val monday = LocalDate.of(2027, 3, 8)
        val wednesday = monday.plusDays(2)
        val request = PlanFixtures.request(daniels)

        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request.copy(startDate = wednesday.toKotlinLocalDate()))).spec

        assertEquals(wednesday, spec.startDate.toJavaLocalDate())
        assertEquals(monday, spec.folderStart.toJavaLocalDate())
        assertEquals(
            PlanRequestValidator.planWeeks(monday, assertNotNull(assertIs<PlanGoalInput.Race>(request.goal).date).toJavaLocalDate()),
            spec.weeks,
        )
    }

    @Test
    fun `an unavailable long-run day is rejected naming that weekday (AC 153)`() {
        val errors = errors(PlanFixtures.request(daniels, unavailableDays = setOf(DayOfWeek.SUNDAY), longRunDay = DayOfWeek.SUNDAY))

        val error = errors.single()
        assertEquals(PlanRequestValidator.FIELD_LONG_RUN_DAY, error.field)
        assertTrue("Sunday" in error.message, error.message)
    }

    @Test
    fun `a null, zero or negative ceiling blocks and asks for a ceiling (AC 154)`() {
        for (ceiling in listOf(null, 0.0, -1.0)) {
            val result = PlanRequestValidator.validate(PlanFixtures.request(daniels, ceiling = ceiling))

            assertEquals(PlanValidation.Blocked(PlanRequestValidator.NO_CEILING_MESSAGE), result, "ceiling $ceiling")
        }
        assertTrue("weekly volume ceiling" in PlanRequestValidator.NO_CEILING_MESSAGE)
    }

    @Test
    fun `the anchor is checked before the ceiling`() {
        val result = PlanRequestValidator.validate(PlanFixtures.request(daniels, anchor = null, ceiling = null))

        assertEquals(PlanValidation.Blocked(PlanRequestValidator.NO_ANCHOR_MESSAGE), result)
    }

    @Test
    fun `no starting weekly volume blocks and asks for one`() {
        val result = PlanRequestValidator.validate(PlanFixtures.request(daniels, currentVolume = null))

        assertEquals(PlanValidation.Blocked(PlanRequestValidator.NO_CURRENT_VOLUME_MESSAGE), result)
    }

    @Test
    fun `a missing ceiling does not hide an invalid field`() {
        val request = PlanFixtures.request(daniels, runsPerWeek = 9, ceiling = null)

        assertEquals(listOf(PlanRequestValidator.FIELD_RUNS_PER_WEEK), errors(request).map { it.field })
    }

    @Test
    fun `the default ceiling is the safe-ramp peak, and absent while the plan cannot be built (AC 59)`() {
        val request = PlanFixtures.request(daniels, ceiling = null, currentVolume = 20 * METERS_PER_MILE)
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request.copy(volumeCeiling = 50 * METERS_PER_MILE))).spec

        assertEquals(PlanGenerator.safeRampPeak(spec), PlanRequestValidator.defaultCeiling(request))
        assertNull(PlanRequestValidator.defaultCeiling(request.copy(anchor = null)))
        assertNull(PlanRequestValidator.defaultCeiling(request.withBasis { copy(currentVolume = null) }))
        assertNull(PlanRequestValidator.defaultCeiling(request.copy(runsPerWeek = 9)))
    }

    /** A 16-week Daniels spec for a 20 mi/week athlete who held 60 mi/week, at a ceiling far above any safe ramp. */
    private fun regainSpec(recentInjury: Boolean): PlanSpec =
        PlanFixtures
            .rampSpec(
                current = 20 * METERS_PER_MILE,
                longest = 8 * METERS_PER_MILE,
                runs = 5,
                ceiling = PlanFixtures.GENEROUS_CEILING,
                weeks = 16,
                established = 60 * METERS_PER_MILE,
            ).withBasis { copy(recentInjury = recentInjury) }

    @Test
    fun `a recent injury turns regain off, so the plan builds from current volume at the build rate (AC 150)`() {
        val injured = regainSpec(recentInjury = true)
        val healthy = regainSpec(recentInjury = false)

        assertEquals(PlanGenerator.safeRampPeak(injured.withBasis { copy(establishedVolume = null) }), PlanGenerator.safeRampPeak(injured))
        assertTrue(PlanGenerator.safeRampPeak(injured) < PlanGenerator.safeRampPeak(healthy))
    }

    /** [spec]'s safe-build warning, against its safe-ramp peak as the plan builder passes it. */
    private fun warning(spec: PlanSpec): SafeBuildWarning? =
        PlanRequestValidator.safeBuildWarning(PlanGenerator.generate(spec), PlanGenerator.safeRampPeak(spec))

    private val miles: (Double) -> String = { "${formatOneDecimal(it / METERS_PER_MILE)} mi" }

    @Test
    fun `the safe-build warning names a recent injury as the reason and the injured, lower peak (AC 150)`() {
        val injuredSpec = regainSpec(recentInjury = true)
        val injured = assertNotNull(warning(injuredSpec))
        val healthy = assertNotNull(warning(regainSpec(recentInjury = false)))

        assertTrue("recent injury" in injured.message(miles), injured.message(miles))
        assertFalse("injury" in healthy.message(miles), healthy.message(miles))
        assertEquals(PlanGenerator.safeRampPeak(injuredSpec), injured.peak)
        assertTrue(injured.peak < healthy.peak)
        assertTrue("the plan will peak at ${miles(PlanGenerator.safeRampPeak(injuredSpec))}." in injured.message(miles))
    }

    @Test
    fun `batch A COR-6 the plan-length and past start errors state their dates as the date fields do, never ISO`() {
        assertEquals(
            "The race date Sat 4 Dec 2027 makes a 53-week plan; plans run ${PlanRequestValidator.PLAN_WEEKS.first} to " +
                "${PlanRequestValidator.PLAN_WEEKS.last} weeks.",
            PlanRequestValidator.planWeeksMessage(LocalDate.of(2027, 12, 4), 53),
        )
        val request = PlanFixtures.request(DanielsMethod(), weeks = 12, runsPerWeek = 5)
        val today = request.today.toJavaLocalDate()
        val past = request.copy(startDate = today.minusDays(1).toKotlinLocalDate())
        val errors = assertIs<PlanValidation.Invalid>(PlanRequestValidator.validate(past)).errors
        val start = errors.single { it.field == PlanRequestValidator.FIELD_START_DATE }.message
        assertEquals(
            "The start date ${formatDisplayDate(today.minusDays(1))} is before today (${formatDisplayDate(today)}).",
            start,
        )
    }

    @Test
    fun `QA-26 the safe-build warning names the plan's own peak week, as the preview's figure and the cap notice do`() {
        for (injury in listOf(true, false)) {
            val spec = regainSpec(recentInjury = injury)
            val plan = PlanGenerator.generate(spec)
            val warning = assertNotNull(PlanRequestValidator.safeBuildWarning(plan, PlanGenerator.safeRampPeak(spec)))
            val built = plan.weeks.maxOf { it.volume }
            assertTrue("the plan will peak at ${miles(built)}." in warning.message(miles), warning.message(miles))
        }
    }

    @Test
    fun `no safe-build warning at the safe-ramp peak, nor within the rounding tolerance above it (AC 62)`() {
        val spec = regainSpec(recentInjury = false)
        val peak = PlanGenerator.safeRampPeak(spec)
        val tolerance = ProgressionRule.roundingTolerance(VolumeUnit.DISTANCE_M)

        assertNull(warning(spec.copy(volumeCeiling = peak)))
        assertNull(warning(spec.copy(volumeCeiling = peak + 1.0)))
        assertNull(warning(spec.copy(volumeCeiling = peak + tolerance)))
        // One per-session step above the peak is a real gap, never inside the tolerance.
        assertNotNull(warning(spec.copy(volumeCeiling = peak + ProgressionRule.perSessionStep(VolumeUnit.DISTANCE_M, null))))
    }

    @Test
    fun `every invalid field is reported at once`() {
        val request =
            PlanFixtures
                .request(daniels, runsPerWeek = 9, unavailableDays = setOf(DayOfWeek.SUNDAY))
                .copy(startDate = LocalDate.of(2027, 3, 1).toKotlinLocalDate())

        val fields = errors(request).map { it.field }

        assertEquals(
            listOf(
                PlanRequestValidator.FIELD_RUNS_PER_WEEK,
                PlanRequestValidator.FIELD_START_DATE,
                PlanRequestValidator.FIELD_LONG_RUN_DAY,
            ),
            fields,
        )
    }

    @Test
    fun `a marathon on a low ceiling is rejected on volumeCeiling naming the minimum`() {
        val twentyMiles = 20 * METERS_PER_MILE
        val request = PlanFixtures.request(daniels, raceDistanceM = MARATHON_M, ceiling = twentyMiles)

        val error = errors(request).single()

        assertEquals(PlanRequestValidator.FIELD_VOLUME_CEILING, error.field)
        val minimumMiles =
            Regex("""at least (\d+\.\d) mi""")
                .find(error.message)
                ?.groupValues
                ?.get(1)
                ?.toDouble()
        assertTrue(minimumMiles != null && minimumMiles > 20.0, error.message)
        assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request.copy(volumeCeiling = minimumMiles * METERS_PER_MILE)))
    }

    @Test
    fun `a ceiling one grid step under the minimum is rejected and the minimum itself accepted (AC 12)`() {
        for (method in listOf(daniels, SinglesMethod())) {
            val request = PlanFixtures.request(method)
            val minimum = PlanFixtures.minimumCeiling(request)
            val step = ProgressionRule.volumeStep(method.volumeUnit)

            assertEquals(0.0, Math.IEEEremainder(minimum, step), 1e-6, "${method.id} minimum $minimum on the grid")
            assertEquals(
                listOf(PlanRequestValidator.FIELD_VOLUME_CEILING),
                errors(request.copy(volumeCeiling = minimum - step)).map { it.field },
                "${method.id}",
            )
            assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request.copy(volumeCeiling = minimum)), "${method.id}")
        }
    }

    @Test
    fun `sessions shrink before a week fails, so a plan fits at every grid value from its minimum to the peak (AC 12)`() {
        val singles = SinglesMethod()
        val minute = ProgressionRule.volumeStep(singles.volumeUnit)
        // 116 and 129 min are ceilings this plan's sessions once failed at between fitting ones.
        val request = PlanFixtures.request(singles, runsPerWeek = 3, ceiling = 129 * minute, currentVolume = 200 * minute)
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec
        val minimum = assertNotNull(PlanRequestValidator.minimumCeiling(spec))

        assertTrue(minimum < 116 * minute, "minimum ${minimum / minute} min")
        assertFalse(PlanGenerator.fitsAt(spec, minimum - minute))
        generateSequence(minimum) { it + minute }
            .takeWhile { it < PlanGenerator.safeRampPeak(spec) }
            .forEach { assertTrue(PlanGenerator.fitsAt(spec, it), "${it / minute} min") }
    }

    @Test
    fun `a ceiling that does not fit names the minimum it fits at, below it or, should one ever fail, above it (MAINT-2)`() {
        val mile = METERS_PER_MILE
        val minute = SECONDS_PER_MINUTE.toDouble()

        assertEquals(
            "The weekly volume ceiling must be at least 21.0 mi for 5 runs a week and this race.",
            PlanRequestValidator.ceilingMessage(20 * mile, 20.95 * mile, 5, VolumeUnit.DISTANCE_M),
        )
        assertEquals(
            "This plan does not fit a weekly volume ceiling of 30.0 mi for 4 runs a week and this race; it fits at 21.0 mi.",
            PlanRequestValidator.ceilingMessage(30 * mile, 21 * mile, 4, VolumeUnit.DISTANCE_M),
        )
        assertEquals(
            "The weekly volume ceiling must be at least 116 min for 3 runs a week and this race.",
            PlanRequestValidator.ceilingMessage(100 * minute, 115.5 * minute, 3, VolumeUnit.TIME_SEC),
        )
    }

    @Test
    fun `when only the safe-ramp peak fits, it is the minimum and the plan validates at it (AC 12)`() {
        val mile = ProgressionRule.volumeStep(daniels.volumeUnit)
        // A 6-week marathon from 26.4 mi over 3 runs peaks just above the marathon, which counts toward the ceiling as it
        // is no longer than the athlete's week: no grid value under the peak holds race week.
        val request = PlanFixtures.request(daniels, weeks = 6, runsPerWeek = 3, raceDistanceM = MARATHON_M, currentVolume = 26.4 * mile)
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec
        val peak = PlanGenerator.safeRampPeak(spec)
        // The case this guards: the peak is off the grid and no grid value below it fits, one step under it included.
        assertNotEquals(0.0, peak % mile, 1e-6)
        assertFalse(PlanGenerator.fitsAt(spec, peak - mile))

        assertEquals(peak, PlanRequestValidator.minimumCeiling(spec))
        assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request.copy(volumeCeiling = peak)))
    }

    @Test
    fun `a plan that does not fit at the safe-ramp peak is blocked without throwing (AC 13)`() {
        // 1 mi a week cannot hold a full week's long run and easy run at the method minimum, at any ceiling.
        val request = PlanFixtures.request(daniels, currentVolume = METERS_PER_MILE)

        val result = PlanRequestValidator.validate(request)

        assertEquals(PlanValidation.Blocked(PlanRequestValidator.NO_FITTING_CEILING_MESSAGE), result)
    }

    @ParameterizedTest(name = "{0} m")
    @ValueSource(doubles = [Double.NaN, Double.POSITIVE_INFINITY, 0.0, -5000.0, 800.0, 50000.0])
    fun `a race distance that is not a mile to a marathon is rejected on raceDistanceM without throwing (COR-4)`(distanceM: Double) {
        for (method in listOf(daniels, SinglesMethod())) {
            val errors = errors(PlanFixtures.request(method, raceDistanceM = distanceM))

            assertEquals(listOf(PlanRequestValidator.FIELD_RACE_DISTANCE), errors.map { it.field }, "${method.id}")
        }
    }

    @ParameterizedTest(name = "{0} m")
    @ValueSource(doubles = [1609.344, 5000.0, 42195.0])
    fun `race distances from a mile to a marathon are accepted`(distanceM: Double) {
        for (method in listOf(daniels, SinglesMethod())) {
            assertIs<PlanValidation.Ok>(
                PlanRequestValidator.validate(PlanFixtures.request(method, raceDistanceM = distanceM)),
                "${method.id}",
            )
        }
    }

    @Test
    fun `an anchor that predicts no race time over the distance is rejected on raceDistanceM`() {
        // A 5 km in 15 s is far past any VDOT the race-time solver brackets.
        val absurd = PlanFixtures.FIVE_K_ANCHOR.copy(timeSec = 15.0)

        val errors = errors(PlanFixtures.request(daniels, anchor = absurd, raceDistanceM = MARATHON_M))

        assertEquals(listOf(PlanRequestValidator.FIELD_RACE_DISTANCE), errors.map { it.field })
    }

    @Test
    fun `absurd anchors are rejected for both methods before any generation (AC 11)`() {
        // An 8:00 5 km predicts a mile under the solver's floor; a 5 km taking 60 000 s predicts no race time at all.
        val tooFast = PlanFixtures.FIVE_K_ANCHOR.copy(timeSec = 480.0) to METERS_PER_MILE
        val tooSlow = PlanFixtures.FIVE_K_ANCHOR.copy(timeSec = 60000.0) to TEN_K_M

        for (method in listOf(daniels, SinglesMethod())) {
            for ((anchor, raceDistanceM) in listOf(tooFast, tooSlow)) {
                val errors = errors(PlanFixtures.request(method, anchor = anchor, raceDistanceM = raceDistanceM))

                assertEquals(listOf(PlanRequestValidator.FIELD_RACE_DISTANCE), errors.map { it.field }, "${method.id} ${anchor.timeSec} s")
            }
        }
    }

    @Test
    fun `an anchor that resolves the race but not 30K is rejected on anchor for Singles (AC 11)`() {
        // A 5 km taking 20 000 s still predicts a 10K, but its 30K falls past the solver's ceiling.
        val slow = PlanFixtures.FIVE_K_ANCHOR.copy(timeSec = 20000.0)

        val errors = errors(PlanFixtures.request(SinglesMethod(), anchor = slow, raceDistanceM = TEN_K_M))

        assertEquals(listOf(PlanRequestValidator.FIELD_ANCHOR), errors.map { it.field })
        assertTrue(errors.single().message.contains("VDOT"), errors.single().message)
        assertNotNull(Vdot.raceTimeSecOrNull(AnchorSelector.anchorVdot(slow), TEN_K_M))
    }

    @Test
    fun `an anchor that resolves a marathon but is too fast for 15K is rejected on anchor for Singles (AC 11)`() {
        // A 5 km in 60 s predicts a marathon above the solver's floor but a 15K below it.
        val fast = PlanFixtures.FIVE_K_ANCHOR.copy(timeSec = 60.0)
        val vdot = AnchorSelector.anchorVdot(fast)
        assertNotNull(Vdot.raceTimeSecOrNull(vdot, MARATHON_M))
        assertNull(Vdot.raceTimeSecOrNull(vdot, FIFTEEN_K_M))

        val errors = errors(PlanFixtures.request(SinglesMethod(), anchor = fast, raceDistanceM = MARATHON_M))

        assertEquals(listOf(PlanRequestValidator.FIELD_ANCHOR), errors.map { it.field })
    }

    @Test
    fun `Daniels checks only the race distance, so an anchor that cannot pace 30K is refused for a 10K only as no runner's (AC 11)`() {
        // The 5 km in 20 000 s Singles refuses for its 30K band (above) still predicts a 10K, and Daniels paces no band
        // distance, so Daniels never tries the 30K: its VDOT of -2.3, under 10, is refused as no runner's fitness (user
        // decision 2026-12-14), not as a distance the method cannot pace.
        val slow = PlanFixtures.FIVE_K_ANCHOR.copy(timeSec = 20000.0)
        assertEquals(emptyList(), daniels.bandRaceDistancesM)
        assertNotNull(Vdot.raceTimeSecOrNull(AnchorSelector.anchorVdot(slow), TEN_K_M))

        val errors = errors(PlanFixtures.request(daniels, anchor = slow, raceDistanceM = TEN_K_M))

        assertEquals(listOf(PlanRequestValidator.FIELD_ANCHOR), errors.map { it.field })
        assertTrue("VDOT 10–100" in errors.single().message, errors.single().message)
        assertFalse("this method can pace" in errors.single().message, errors.single().message)
    }

    @Test
    fun `an anchor under VDOT 10 is refused on anchor, and one at VDOT 10 is not`() {
        // A 5K in 71:24 is VDOT 9.9; in 70:55, just over VDOT 10.
        val under = PlanFixtures.FIVE_K_ANCHOR.copy(timeSec = 4284.0)
        val at = PlanFixtures.FIVE_K_ANCHOR.copy(timeSec = 4255.0)
        assertEquals(9.9, AnchorSelector.anchorVdot(under), 0.01)
        assertTrue(AnchorSelector.anchorVdot(at) >= Vdot.MIN_PLAUSIBLE_VDOT)

        for (method in listOf(daniels, SinglesMethod())) {
            val refused = errors(PlanFixtures.request(method, anchor = under, raceDistanceM = FIVE_K_M))
            assertEquals(listOf(PlanRequestValidator.FIELD_ANCHOR), refused.map { it.field }, "${method.id}")
            assertTrue("VDOT 10–100" in refused.single().message, refused.single().message)
            val accepted = PlanRequestValidator.validate(PlanFixtures.request(method, anchor = at, raceDistanceM = FIVE_K_M))
            val anchorErrors =
                (accepted as? PlanValidation.Invalid)?.errors.orEmpty().filter {
                    it.field ==
                        PlanRequestValidator.FIELD_ANCHOR
                }
            assertEquals(emptyList(), anchorErrors, "${method.id}")
        }
    }

    @Test
    fun `a slow runner below Daniels' table gets a plan from either method`() {
        // A 33:20 5K is about VDOT 27: a real runner, paced however slow, not an anchor to refuse.
        val slow = PlanFixtures.FIVE_K_ANCHOR.copy(timeSec = 2000.0)
        assertEquals(27.0, AnchorSelector.anchorVdot(slow), 0.5)

        for ((method, distanceM) in listOf(daniels to HALF_MARATHON_M, SinglesMethod() to TEN_K_M)) {
            val request =
                PlanFixtures.request(
                    method,
                    weeks = 16,
                    raceDistanceM = distanceM,
                    anchor = slow,
                    currentVolume =
                        15 * METERS_PER_MILE,
                )

            assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request), "${method.id}")
            PlanFixtures.assertIntentHolds(PlanFixtures.generate(request))
        }
    }

    @Test
    fun `an anchor faster than any runner is rejected on anchor, though the solver could pace it`() {
        // A 10:30 5K is about VDOT 105, past the fastest plausible VDOT 100.
        val fast = PlanFixtures.FIVE_K_ANCHOR.copy(timeSec = 630.0)
        assertNotNull(Vdot.raceTimeSecOrNull(AnchorSelector.anchorVdot(fast), TEN_K_M))

        for (method in listOf(daniels, SinglesMethod())) {
            val errors = errors(PlanFixtures.request(method, anchor = fast, raceDistanceM = TEN_K_M))

            assertEquals(listOf(PlanRequestValidator.FIELD_ANCHOR), errors.map { it.field }, "${method.id}")
            assertTrue("VDOT" in errors.single().message, errors.single().message)
        }
    }

    @Test
    fun `a ceiling above the largest buildable one is rejected on volumeCeiling`() {
        val errors = errors(PlanFixtures.request(daniels, ceiling = PlanGenerator.LARGEST_CEILING * 2))

        assertEquals(listOf(PlanRequestValidator.FIELD_VOLUME_CEILING), errors.map { it.field })
    }

    @Test
    fun `realistic absolute ceilings are accepted and the minimums stay well under them (TEST-8)`() {
        val singles = SinglesMethod()
        // Synthetic AGENTS.md-scale weeks: a 25 mi 10 km block, a 45 mi marathon block, five hours of Singles.
        val realistic =
            listOf(
                PlanFixtures.request(daniels, runsPerWeek = 5, raceDistanceM = TEN_K_M, ceiling = 25 * METERS_PER_MILE),
                PlanFixtures.request(daniels, runsPerWeek = 5, raceDistanceM = MARATHON_M, ceiling = 45 * METERS_PER_MILE),
                PlanFixtures.request(daniels, runsPerWeek = 4, raceDistanceM = TEN_K_M, ceiling = 20 * METERS_PER_MILE),
                PlanFixtures.request(singles, runsPerWeek = 5, raceDistanceM = TEN_K_M, ceiling = 300.0 * 60),
                PlanFixtures.request(singles, runsPerWeek = 4, raceDistanceM = HALF_MARATHON_M, ceiling = 240.0 * 60),
            )
        for (request in realistic) {
            assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request), "${request.method.id} ${request.volumeCeiling}")
        }
        assertTrue(PlanFixtures.minimumCeiling(realistic[0]) <= 18 * METERS_PER_MILE, "Daniels 10 km minimum")
        assertTrue(PlanFixtures.minimumCeiling(realistic[1]) <= 42 * METERS_PER_MILE, "Daniels marathon minimum")
        assertTrue(PlanFixtures.minimumCeiling(realistic[3]) <= 270.0 * 60, "Singles 10 km minimum")
    }
}
