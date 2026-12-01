package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PlanFixtures.TODAY
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertIs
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
        assertEquals(PlanRequestValidator.defaultStartDate(TODAY), spec.startDate)
    }

    @Test
    fun `a chosen Monday not before today is accepted (AC 152)`() {
        val monday = LocalDate.of(2027, 3, 8)
        val request = PlanFixtures.request(daniels).copy(startDate = monday, today = monday)

        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec

        assertEquals(monday, spec.startDate)
    }

    @Test
    fun `a non-Monday or past start is rejected on startDate (AC 152)`() {
        val request = PlanFixtures.request(daniels)

        val nonMonday = errors(request.copy(startDate = LocalDate.of(2027, 3, 9)))
        val past = errors(request.copy(startDate = LocalDate.of(2027, 3, 1)))

        assertEquals(listOf(PlanRequestValidator.FIELD_START_DATE), nonMonday.map { it.field })
        assertEquals(listOf(PlanRequestValidator.FIELD_START_DATE), past.map { it.field })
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
    fun `every invalid field is reported at once`() {
        val request =
            PlanFixtures
                .request(daniels, runsPerWeek = 9, unavailableDays = setOf(DayOfWeek.SUNDAY))
                .copy(startDate = LocalDate.of(2027, 3, 9))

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
    fun `a ceiling just under the minimum is rejected and the minimum itself accepted`() {
        for (method in listOf(daniels, SinglesMethod())) {
            val request = PlanFixtures.request(method)
            val minimum = PlanFixtures.minimumCeiling(request)

            assertEquals(
                listOf(PlanRequestValidator.FIELD_VOLUME_CEILING),
                errors(request.copy(volumeCeiling = minimum * 0.99)).map { it.field },
                "${method.id}",
            )
            assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request.copy(volumeCeiling = minimum)), "${method.id}")
        }
    }
}
