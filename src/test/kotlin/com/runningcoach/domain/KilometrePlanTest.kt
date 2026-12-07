package com.runningcoach.domain

import com.runningcoach.testing.IcuText
import com.runningcoach.testing.PlanFixtures
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** QA-6: a plan written in kilometres, for a runner whose display unit is kilometres, and how it reads back. */
class KilometrePlanTest {
    private val zones = Vdot.zones(40.0)
    private val mileText = Regex("""\d mi\b|\dmi\b|/mi\b""")

    /** [band] as a `/km` pace target, whole seconds per kilometre. */
    private fun perKm(band: PaceBand): String {
        fun pace(secPerMi: Double) = formatDuration((secPerMi * METERS_PER_KM / METERS_PER_MILE).roundToLong())
        return "${pace(band.fastSecPerMi)}/km-${pace(band.slowSecPerMi)}/km"
    }

    private fun km(
        label: String,
        metres: Double,
        pace: PaceBand = zones.e,
        intensity: StepIntensity = StepIntensity.ACTIVE,
    ) = LeafStep(label, null, metres, DistanceUnit.KM, pace, intensity)

    private val session =
        listOf(
            km(StepLabels.WARM_UP, 1600.0, intensity = StepIntensity.WARMUP),
            RepeatBlock(
                4,
                listOf(
                    km(StepLabels.T, 1600.0, zones.t, StepIntensity.INTERVAL),
                    LeafStep(StepLabels.JOG, 60, null, null, zones.rest, StepIntensity.REST),
                ),
            ),
            km(StepLabels.COOL_DOWN, 1600.0, intensity = StepIntensity.COOLDOWN),
        )

    /** A [method] plan for a 30-mile-a-week runner at the default ceiling, written in [unit]. */
    private fun plan(
        method: TrainingMethod,
        unit: DistanceUnit,
        raceDistanceM: Double = TEN_K_M,
        weeks: Int = 12,
    ): GeneratedPlan {
        val request =
            PlanFixtures
                .requestAtMiles(method, miles = 30, weeks = weeks, runsPerWeek = 5, raceDistanceM = raceDistanceM)
                .copy(distanceUnit = unit)
        return PlanFixtures.planAt(request, assertNotNull(PlanRequestValidator.defaultCeiling(request)))
    }

    /** [plan] as the analysis reads it once written and read back from intervals.icu, in [unit]. */
    private fun readBack(
        plan: GeneratedPlan,
        unit: DistanceUnit = plan.spec.distanceUnit,
    ): AnalysedPlan {
        val spec = plan.spec
        return WorkoutClassifier.classify(
            plan.previewFolder,
            IcuText.readBack(plan),
            spec.method,
            spec.raceDate?.toJavaLocalDate(),
            requestedStartDate = spec.startDate.toJavaLocalDate(),
            distanceUnit = unit,
        )
    }

    @Test
    fun `batch B COR-1 a Post-race plan in km sizes its recovery runs in tenths of a km, as a mile plan does in tenths of a mile`() {
        val request = PlanFixtures.postRaceRequest(DanielsMethod(), TEN_K_M, runsPerWeek = 5)
        val race = assertIs<PlanGoalInput.PostRace>(request.goal)
        val plans =
            DistanceUnit.entries.associateWith { unit ->
                PlanFixtures.generate(request.copy(distanceUnit = unit, goal = race.copy(vRace = 30 * METERS_PER_KM)))
            }
        val km = plans.getValue(DistanceUnit.KM)
        // A 10K's recovery: days 1-4 at half and days 5-7 at three quarters of 30 km over 5 runs.
        val raceDay = request.startDate!!.toJavaLocalDate().minusDays(1)
        val recovery = km.workouts.filter { it.date.toJavaLocalDate() <= raceDay.plusDays(7) }
        assertTrue(recovery.isNotEmpty())
        for (w in recovery) {
            val day =
                java.time.temporal.ChronoUnit.DAYS
                    .between(raceDay, w.date.toJavaLocalDate())
                    .toInt()
            val expected = if (day <= 4) 3000.0 else 4500.0
            // A run with strides fits its strides inside the cap.
            if ("Strides" in w.name) {
                assertTrue(w.volume <= expected + 1e-6, "day $day ${w.name} ${w.volume}")
            } else {
                assertEquals(expected, w.volume, 1e-6, "day $day ${w.name}")
            }
        }
        // The same run days as the mile plan of the same volume.
        assertEquals(plans.getValue(DistanceUnit.MI).workouts.map { it.date }, km.workouts.map { it.date })
    }

    @Test
    fun `a km step is written in km at a per-km pace, and the text read back writes the same text`() {
        val easy = km(StepLabels.EASY, 7200.0)
        assertEquals("- easy 7.2km ${perKm(zones.e)} Pace intensity=active", WorkoutEncoder.encodeLeaf(easy, paceUnit = DistanceUnit.KM))

        val steps = listOf(easy) + session
        val text = WorkoutEncoder.encode(steps, DistanceUnit.KM)
        assertFalse(mileText.containsMatchIn(text), text)
        val read = IcuText.doc(text)

        assertEquals(text, WorkoutEncoder.encode(read.steps, DistanceUnit.KM))
        assertTrue(read.leaves().filter { it.distanceM != null }.all { it.distanceUnit == DistanceUnit.KM }, "${read.leaves()}")
        // A pace read back per km is the band written, to the whole second per km it was written at.
        WorkoutDoc(steps).leaves().zip(read.leaves()).forEach { (written, back) ->
            val w = checkNotNull(written.pace)
            val b = checkNotNull(back.pace)
            assertEquals(w.fastSecPerMi, b.fastSecPerMi, 1.0)
            assertEquals(w.slowSecPerMi, b.slowSecPerMi, 1.0)
        }
    }

    @Test
    fun `titles state a distance in km, whole or to 0_1 km, and derive again from their own title`() {
        val easy = WorkoutDoc(listOf(km(StepLabels.EASY, 7200.0)))
        val long = WorkoutDoc(listOf(km(StepLabels.LONG, 16000.0)))
        val strides =
            WorkoutDoc(
                listOf(
                    km(StepLabels.EASY, 5800.0),
                    RepeatBlock(
                        6,
                        listOf(
                            LeafStep(StepLabels.STRIDES, 20, null, null, zones.r, StepIntensity.ACTIVE),
                            LeafStep(StepLabels.WALK_BACK, 60, null, null, zones.rest, StepIntensity.REST),
                        ),
                    ),
                ),
            )
        val title = { doc: WorkoutDoc, current: String? -> TitleDeriver.derive(doc, current, TitleStyle.DISTANCE, DistanceUnit.KM) }

        assertEquals("Easy 7.2 km", title(easy, null))
        assertEquals("Long Run 16 km", title(long, null))
        assertEquals("Easy 5.8 km + 6 Strides", title(strides, null))
        assertEquals("4 x 1600 m @ Threshold", title(WorkoutDoc(session), null))
        listOf(easy, long, strides).forEach { assertEquals(title(it, null), title(it, title(it, null))) }
        // A name given in miles keeps its base and states its distance in km.
        assertEquals("Recovery 7.2 km", title(easy, "Recovery 4.5 mi"))
        // In miles, as every plan before kilometres were written.
        assertEquals("Easy 4.5 mi", TitleDeriver.derive(easy, null, TitleStyle.DISTANCE))
    }

    @ParameterizedTest
    @CsvSource("10000.0, 12", "21097.5, 16", "42195.0, 18")
    fun `a Daniels plan in km writes every title, distance and pace in km, every run to 0_1 km`(
        raceDistanceM: Double,
        weeks: Int,
    ) {
        val plan = plan(DanielsMethod(), DistanceUnit.KM, raceDistanceM, weeks)

        plan.workouts.forEach { w ->
            assertFalse(mileText.containsMatchIn(w.name), w.name)
            assertFalse(mileText.containsMatchIn(checkNotNull(w.description)), w.description)
            assertTrue("/km" in checkNotNull(w.description), w.description)
            WorkoutDoc(w.steps).leaves().filter { it.distanceM != null && !it.hasLabel(StepLabels.RACE) }.forEach { leaf ->
                assertEquals(DistanceUnit.KM, leaf.distanceUnit, "${w.name}: $leaf")
                val tenths = checkNotNull(leaf.distanceM) / 100.0
                assertTrue(abs(tenths - Math.round(tenths)) < 1e-6, "${w.name}: ${leaf.distanceM}")
            }
        }
        assertTrue(plan.workouts.any { it.name.matches(Regex("""Easy \d+(\.\d)? km""")) }, plan.workouts.map { it.name }.toString())
        assertTrue(plan.workouts.any { it.name.matches(Regex("""Long Run \d+(\.\d)? km""")) }, plan.workouts.map { it.name }.toString())
    }

    @ParameterizedTest
    @CsvSource(
        "DANIELS, 10000.0, 12",
        "DANIELS, 42195.0, 18",
        "SINGLES, 10000.0, 12",
        "SINGLES, 21097.5, 16",
    )
    fun `a km plan passes every plan check and its pre-write verification, as a mile plan does`(
        methodName: String,
        raceDistanceM: Double,
        weeks: Int,
    ) {
        val method = if (methodName == "DANIELS") DanielsMethod() else SinglesMethod()
        val plan = plan(method, DistanceUnit.KM, raceDistanceM, weeks)

        val checks = RulesEngine.planChecks(plan, PlanFixtures.TODAY)
        assertTrue(
            checks.all { it.finding == null },
            checks.filter { it.finding != null }.joinToString { "${it.rule}: ${it.finding?.reason}" },
        )
        val report = PlanVerifier.preWrite(plan, PlanFixtures.TODAY)
        assertTrue(report.passed, report.failing.toString())
    }

    @ParameterizedTest
    @ValueSource(strings = ["10000.0", "42195.0"])
    fun `a Singles plan in km keeps its titles and timed steps and writes its paces per km`(raceDistanceM: Double) {
        val miles = plan(SinglesMethod(), DistanceUnit.MI, raceDistanceM, 16)
        val km = plan(SinglesMethod(), DistanceUnit.KM, raceDistanceM, 16)

        assertEquals(miles.workouts.map { it.name }, km.workouts.map { it.name })
        assertEquals(miles.workouts.map { it.steps }, km.workouts.map { it.steps })
        // The same text but for its paces, written per km.
        assertEquals(
            miles.workouts.map { w ->
                w.description?.replace(WorkoutEncoder.encode(w.steps), WorkoutEncoder.encode(w.steps, DistanceUnit.KM))
            },
            km.workouts.map { it.description },
        )
        km.workouts.forEach { w ->
            assertFalse("/mi" in checkNotNull(w.description), w.description)
            assertTrue(WorkoutDoc(w.steps).leaves().none { it.distanceM != null && !it.hasLabel(StepLabels.RACE) }, w.name)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["DANIELS", "SINGLES"])
    fun `a km plan read back from intervals_icu verifies and classifies as it was built`(methodName: String) {
        val method = if (methodName == "DANIELS") DanielsMethod() else SinglesMethod()
        val plan = plan(method, DistanceUnit.KM)
        val built =
            WorkoutClassifier.classify(
                plan.previewFolder,
                plan.written(),
                method,
                plan.spec.raceDate?.toJavaLocalDate(),
                requestedStartDate = plan.spec.startDate.toJavaLocalDate(),
            )
        val read = readBack(plan)

        val report = PlanVerifier.preWrite(read, plan.spec.raceDate?.toJavaLocalDate(), plan.intent, PlanFixtures.TODAY)
        assertTrue(report.passed, report.failing.toString())
        assertEquals(built.workouts.map { it.kind }, read.workouts.map { it.kind })
        built.workouts.zip(read.workouts).forEach { (b, r) ->
            assertEquals(b.volume, r.volume, b.volume * 0.002, r.workout.name)
            assertEquals(b.zoneDistanceM.keys, r.zoneDistanceM.keys, r.workout.name)
        }
        val checks = RulesEngine.planChecks(plan, PlanFixtures.TODAY)
        assertTrue(checks.all { it.finding == null })
    }

    @Test
    fun `a km plan's titles fail verification when read as miles, so the plan's unit is what titles are checked in`() {
        val plan = plan(DanielsMethod(), DistanceUnit.KM)

        val asMiles =
            PlanVerifier.preWrite(
                readBack(plan, DistanceUnit.MI),
                plan.spec.raceDate?.toJavaLocalDate(),
                plan.intent,
                PlanFixtures.TODAY,
            )

        assertEquals(listOf(CheckNames.TITLE), asMiles.failing.map { it.name })
    }

    /** The limited-day card on [plan]'s first easy run from today, read back in [unit], at a 20-minute cap. */
    private fun limitedEdit(
        plan: GeneratedPlan,
        unit: DistanceUnit,
    ): Suggestion {
        val analysed = readBack(plan, unit)
        val easy = analysed.workouts.first { it.kind == WorkoutKind.EASY && it.date > PlanFixtures.TODAY.toKotlinLocalDate() }
        val span = CalendarSpan(-1, SpanKind.AWAY, easy.date, easy.date, "", null, Availability.LIMITED, capSec = 20 * SECONDS_PER_MINUTE)
        val input =
            RuleFixtures
                .input(
                    analysed,
                    PlanFixtures.TODAY,
                ).copy(calendarSpans = listOf(span), raceDate = plan.spec.raceDate?.toJavaLocalDate())
        return RulesEngine.analyse(input).single { it.ruleId == RuleIds.LIMITED && it.targetWorkoutId == easy.workout.id }
    }

    @Test
    fun `an edit Accept writes to a km plan keeps km in its title, its step and its pace`() {
        val edit = limitedEdit(plan(DanielsMethod(), DistanceUnit.KM), DistanceUnit.KM)
        val after = checkNotNull(edit.after)

        assertTrue(edit.writable)
        assertTrue(after.name.matches(Regex("""Easy \d+(\.\d)? km""")), after.name)
        assertTrue(Regex("""- easy \d+(\.\d)?km \d+:\d{2}/km-\d+:\d{2}/km Pace""").containsMatchIn(after.text), after.text)
        assertFalse(mileText.containsMatchIn(after.text + after.name), after.shown)
        assertTrue(" km" in edit.reason && !mileText.containsMatchIn(edit.reason), edit.reason)
    }

    @Test
    fun `an edit to a mile plan, as one written before kilometres, keeps miles`() {
        val edit = limitedEdit(plan(DanielsMethod(), DistanceUnit.MI), DistanceUnit.MI)
        val after = checkNotNull(edit.after)

        assertTrue(after.name.matches(Regex("""Easy \d+\.\d mi""")), after.name)
        assertTrue(Regex("""- easy \d+(\.\d+)?mi \d+:\d{2}/mi-\d+:\d{2}/mi Pace""").containsMatchIn(after.text), after.text)
        assertFalse("/km" in after.text, after.text)
    }

    @Test
    fun `a step an edit inserts beside km lines writes its pace per km`() {
        val text = WorkoutEncoder.encode(listOf(km(StepLabels.EASY, 8000.0)), DistanceUnit.KM)
        val read = IcuText.doc(text).steps
        val split = listOf(km(StepLabels.EASY, 5000.0), km("injury cut", 3000.0))

        val edited = assertNotNull(WorkoutTextEditor.edit(text, read, split))

        assertEquals(2, edited.lines().count { it.startsWith("- ") }, edited)
        assertFalse(mileText.containsMatchIn(edited), edited)
    }
}
