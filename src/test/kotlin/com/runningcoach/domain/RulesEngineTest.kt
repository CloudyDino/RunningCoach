package com.runningcoach.domain

import com.runningcoach.domain.RuleFixtures.D_BANDS
import com.runningcoach.domain.RuleFixtures.START
import com.runningcoach.domain.RuleFixtures.VDOT
import com.runningcoach.domain.RuleFixtures.afterLeaves
import com.runningcoach.domain.RuleFixtures.easyMi
import com.runningcoach.domain.RuleFixtures.iRep
import com.runningcoach.domain.RuleFixtures.input
import com.runningcoach.domain.RuleFixtures.limitedDays
import com.runningcoach.domain.RuleFixtures.longMi
import com.runningcoach.domain.RuleFixtures.mi
import com.runningcoach.domain.RuleFixtures.plan
import com.runningcoach.domain.RuleFixtures.session
import com.runningcoach.domain.RuleFixtures.tRep
import com.runningcoach.domain.RuleFixtures.workout
import com.runningcoach.testing.weekCards
import com.runningcoach.testing.weekEditIds
import com.runningcoach.testing.weekEdits
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinLocalDateTime
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Small plans and inputs shared by the rules-engine tests: a synthetic folder starting on Monday [START]. */
internal object RuleFixtures {
    val START: LocalDate = LocalDate.of(2027, 3, 1)
    const val FOLDER_ID = 900L
    const val VDOT = 40.0
    val DANIELS = DanielsMethod()
    val SINGLES = SinglesMethod()
    val D_BANDS = DANIELS.bands(VDOT)
    val S_BANDS = SINGLES.bands(VDOT)

    fun mi(miles: Double) = miles * METERS_PER_MILE

    fun easyMi(
        miles: Double,
        label: String = StepLabels.EASY,
    ) = LeafStep(label, null, mi(miles), DistanceUnit.MI, D_BANDS.e, StepIntensity.ACTIVE)

    fun longMi(miles: Double) = easyMi(miles, StepLabels.LONG)

    fun easyMin(
        minutes: Int,
        label: String = StepLabels.EASY,
    ) = LeafStep(label, minutes * SECONDS_PER_MINUTE, null, null, S_BANDS.e, StepIntensity.ACTIVE)

    fun tRep(miles: Double = 1.0) = LeafStep(StepLabels.T, null, mi(miles), DistanceUnit.MI, D_BANDS.t, StepIntensity.INTERVAL)

    fun iRep(km: Double = 1.0) = LeafStep(StepLabels.I, null, km * 1000, DistanceUnit.KM, D_BANDS.i, StepIntensity.INTERVAL)

    fun rRep(km: Double = 0.4) = LeafStep(StepLabels.R, null, km * 1000, DistanceUnit.KM, D_BANDS.r, StepIntensity.INTERVAL)

    fun subTRep(minutes: Int) = LeafStep(StepLabels.SUB_T, minutes * SECONDS_PER_MINUTE, null, null, S_BANDS.subT10, StepIntensity.INTERVAL)

    /** A Daniels session: 1 mi warm-up, [reps] × [rep] with a 60 s jog, 1 mi cool-down. */
    fun session(
        reps: Int,
        rep: LeafStep,
    ): List<StepNode> =
        listOf(
            LeafStep(StepLabels.WARM_UP, null, mi(1.0), DistanceUnit.MI, D_BANDS.e, StepIntensity.WARMUP),
            RepeatBlock(reps, listOf(rep, LeafStep(StepLabels.JOG, 60, null, null, D_BANDS.rest, StepIntensity.REST))),
            LeafStep(StepLabels.COOL_DOWN, null, mi(1.0), DistanceUnit.MI, D_BANDS.e, StepIntensity.COOLDOWN),
        )

    /** A Singles session: 10 min warm-up, [reps] × [minutes] sub-T with a 60 s jog, 10 min cool-down. */
    fun singlesSession(
        reps: Int,
        minutes: Int,
    ): List<StepNode> =
        listOf(
            easyMin(10, StepLabels.WARM_UP).copy(intensity = StepIntensity.WARMUP),
            RepeatBlock(reps, listOf(subTRep(minutes), LeafStep(StepLabels.JOG, 60, null, null, S_BANDS.rest, StepIntensity.REST))),
            easyMin(10, StepLabels.COOL_DOWN).copy(intensity = StepIntensity.COOLDOWN),
        )

    /** A workout as the app writes it: its description is its encoded steps when they encode. */
    fun workout(
        id: Long,
        day: Int,
        steps: List<StepNode>,
        name: String = "Run $id",
    ) = PlanWorkout(
        id,
        FOLDER_ID,
        day,
        name,
        if (WorkoutClassifier.isFullyEncodable(WorkoutDoc(steps))) WorkoutEncoder.encode(steps) else null,
        WorkoutDoc(steps),
    )

    fun plan(
        workouts: List<PlanWorkout>,
        method: TrainingMethod = DANIELS,
        raceDate: LocalDate? = null,
    ): AnalysedPlan =
        WorkoutClassifier.classify(FolderSnapshot(FOLDER_ID, "Spring", START), workouts, method, raceDate?.toKotlinLocalDate())

    /** Input with [plan] and a non-binding spike baseline, so other rule tests stay isolated from the 30-day rule. */
    fun input(
        plan: AnalysedPlan?,
        today: LocalDate = START,
    ) = AnalysisInput(
        today = today.toKotlinLocalDate(),
        plan = plan,
        methodKnown = true,
        runsPerWeek = 5,
        volumeCeiling = null,
        activities = emptyList(),
        activitiesFrom = today.minusWeeks(LOOKBACK_WEEKS.toLong()).toKotlinLocalDate(),
        wellness = emptyList(),
        injuryReports = emptyList(),
        anchorVdot = null,
        thresholdPaceSetting = null,
        raceDate = null,
        completedWorkouts = emptyList(),
        rejectedFingerprints = emptySet(),
        athleteBasis =
            plan?.let {
                val unit = ProgressionRule.perSessionStep(it.method.volumeUnit, it.paces[Zone.E]?.fastSecPerMi)
                ProgressionBasis(recentRuns = listOf(RunVolume(today.minusDays(1).toKotlinLocalDate(), 100 * unit)))
            } ?: ProgressionBasis(),
    )

    /** The proposed workout's steps in execution order. */
    fun afterLeaves(s: Suggestion): List<LeafStep> = WorkoutDoc(checkNotNull(checkNotNull(s.after).steps)).leaves()

    /**
     * Days [first] to [last] from [START] limited to [miles] of easy running at the slow edge of the E band: each easy run
     * over it gets one targeted Limited trim (SPEC AC 80), an ordinary single-workout edit.
     */
    fun limitedDays(
        first: Int,
        last: Int = first,
        miles: Double = 3.0,
    ) = CalendarSpan(
        -1,
        SpanKind.AWAY,
        START.plusDays(first.toLong()),
        START.plusDays(last.toLong()),
        "",
        null,
        Availability.LIMITED,
        capSec = ceil(miles * D_BANDS.e.slowSecPerMi).toInt() + 1,
    )
}

class RulesEngineTest {
    // Week 0: easy runs on days 0 and 4, a T session over its cap (day 1), an I session as a second quality day (day 3).
    private val mixed =
        plan(
            listOf(
                workout(1, 0, listOf(easyMi(5.0))),
                workout(2, 1, session(4, tRep())),
                workout(3, 3, session(3, iRep())),
                workout(4, 4, listOf(easyMi(5.0))),
                workout(5, 6, listOf(longMi(8.0))),
            ),
        )

    private fun mixedInput(withWellness: Boolean = true) =
        input(mixed).copy(
            volumeCeiling = mi(25.0),
            anchorVdot = VDOT,
            wellness =
                if (withWellness) {
                    listOf(
                        WellnessRecord(START.minusDays(1).toKotlinLocalDate(), mapOf("injury" to 3.0)),
                    )
                } else {
                    emptyList()
                },
        )

    private fun List<Suggestion>.keys() = map { it.ruleId to it.targetWorkoutId }

    @Test
    fun `analysing identical inputs twice gives equal suggestions in equal order (AC 28)`() {
        val first = RulesEngine.analyse(mixedInput())

        assertTrue(first.isNotEmpty())
        assertEquals(first, RulesEngine.analyse(mixedInput()))
    }

    @Test
    fun `suggestions run confirm, rule 8, rule 0, Away, Limited, rules 1 to 7, threshold, by date then id, undated last (AC 29)`() {
        assertEquals(
            listOf(
                RuleIds.INJURY_CONFIRM to null,
                RuleIds.rule(1) to null,
                RuleIds.rule(3) to 2L,
                RuleIds.rule(6) to 3L,
                RuleIds.THRESHOLD to null,
            ),
            RulesEngine.analyse(mixedInput()).keys(),
        )
        // Rule 1's one card for the week trims both easy runs, in date order.
        assertEquals(listOf(1L, 4L), RulesEngine.analyse(mixedInput()).weekEditIds())

        // Two runs on one day, each trimmed on its own, run by id, and rule 1's undated week card after them.
        val sameDay =
            plan(listOf(workout(7, 2, listOf(easyMi(5.0))), workout(6, 2, listOf(easyMi(5.0))), workout(5, 6, listOf(longMi(8.0)))))
        val limited = RulesEngine.analyse(input(sameDay).copy(calendarSpans = listOf(limitedDays(2))))
        assertEquals(listOf(6L, 7L), limited.filter { it.ruleId == RuleIds.LIMITED }.map { it.targetWorkoutId })
        val rule1 = RulesEngine.analyse(input(sameDay).copy(volumeCeiling = mi(4.0), calendarSpans = listOf(limitedDays(2))))
        assertEquals(
            listOf(RuleIds.LIMITED to 6L, RuleIds.LIMITED to 7L, RuleIds.rule(1) to null),
            rule1.keys().filter { it.first != RuleIds.AWAY },
        )

        // An Away card and a Limited card follow rule 0's place (SPEC AC 61, 80).
        val spans =
            listOf(
                span(SpanKind.AWAY, START.plusDays(3), START.plusDays(3)),
                span(SpanKind.AWAY, START.plusDays(6), START.plusDays(6), Availability.LIMITED),
            )
        assertEquals(
            listOf(
                RuleIds.INJURY_CONFIRM,
                RuleIds.AWAY,
                RuleIds.LIMITED,
                RuleIds.rule(1),
                RuleIds.rule(3),
                RuleIds.rule(6),
                RuleIds.THRESHOLD,
            ),
            RulesEngine.analyse(mixedInput().copy(calendarSpans = spans)).map { it.ruleId }.distinct(),
        )
        // After an 11-day layoff ending yesterday, rule 0's cards come before them.
        val runDays = setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY, DayOfWeek.SUNDAY)
        val runs =
            generateSequence(START.minusWeeks(LOOKBACK_WEEKS.toLong())) { it.plusDays(1) }
                .takeWhile { it < START.minusDays(11) }
                .filter { it.dayOfWeek in runDays }
                .map { RunActivity("a$it", it.atTime(7, 0).toKotlinLocalDateTime(), "Run", mi(5.0), 3000, 3000, false, null) }
                .toList()
        val withLayoff = RulesEngine.analyse(mixedInput().copy(calendarSpans = spans, activities = runs)).map { it.ruleId }.distinct()
        assertEquals(listOf(RuleIds.INJURY_CONFIRM, RuleIds.rule(0), RuleIds.AWAY, RuleIds.LIMITED), withLayoff.take(4), "$withLayoff")
    }

    @Test
    fun `every suggestion has a reason, a known rule id and a book citation with a chapter (AC 30)`() {
        val ruleId = Regex("""§6 rule [0-8]|§6 rule 8 confirm|threshold""")
        val books = listOf("Daniels' Running Formula", "The Norwegian Singles Method", "Run Faster")
        val all =
            RulesEngine.analyse(mixedInput()) +
                RulesEngine.analyse(mixedInput().copy(injuryReports = listOf(InjuryReport(START, "sore foot", null))))

        assertTrue(all.size > 6)
        for (s in all) {
            assertTrue(s.reason.isNotBlank(), "empty reason: $s")
            assertTrue(ruleId.matches(s.ruleId), "rule id ${s.ruleId}")
            assertTrue("ch." in s.citation && books.any { it in s.citation }, "citation ${s.citation}")
        }
    }

    @Test
    fun `an unresolved injury report leaves only rule 8 suggestions, even over the ceiling (AC 31)`() {
        val result = RulesEngine.analyse(mixedInput().copy(injuryReports = listOf(InjuryReport(START, "sore foot", null))))

        assertTrue(result.isNotEmpty())
        assertTrue(result.all { it.ruleId == RuleIds.rule(8) }, result.keys().toString())
    }

    private fun span(
        kind: SpanKind,
        first: LocalDate,
        last: LocalDate,
        availability: Availability = Availability.UNAVAILABLE,
        sports: List<String>? = null,
    ) = CalendarSpan(70, kind, first, last, "Calf strain", null, availability, canTrainSports = sports)

    private fun List<Suggestion>.withoutCalendarSource() = map { it.copy(reason = it.reason.removeSuffix(CALENDAR_SOURCE)) }

    @Test
    fun `an INJURED or SICK span covering today overrides like an open report from its first day, naming the calendar (§0b AC 32)`() {
        // Begun earlier and running on, ending today, and a one-day event for today alone (no end date).
        val ranges = listOf(START.minusDays(2) to START.plusDays(3), START.minusDays(2) to START, START to START)
        for (kind in listOf(SpanKind.INJURED, SpanKind.SICK)) {
            for ((first, last) in ranges) {
                val fromSpan = RulesEngine.analyse(mixedInput().copy(calendarSpans = listOf(span(kind, first, last))))
                val fromReport = RulesEngine.analyse(mixedInput().copy(injuryReports = listOf(InjuryReport(first, "sore calf", null))))

                assertTrue(fromSpan.isNotEmpty() && fromSpan.all { it.ruleId == RuleIds.rule(8) }, "$kind $first $last ${fromSpan.keys()}")
                assertTrue(fromSpan.all { it.reason.endsWith(CALENDAR_SOURCE) })
                assertEquals(fromReport, fromSpan.withoutCalendarSource())
            }
        }
    }

    @Test
    fun `an INJURED span that started 120 days ago and covers today gives the same override (§0b AC 149)`() {
        val first = START.minusDays(120)
        val fromSpan = RulesEngine.analyse(mixedInput().copy(calendarSpans = listOf(span(SpanKind.INJURED, first, START.plusDays(10)))))
        val fromReport = RulesEngine.analyse(mixedInput().copy(injuryReports = listOf(InjuryReport(first, "sore calf", null))))

        assertEquals(listOf(RuleIds.rule(8) to 5L), fromSpan.keys())
        assertEquals(fromReport, fromSpan.withoutCalendarSource())
    }

    @Test
    fun `an in-app report starting within an INJURED span gives exactly one rule 8 suggestion, from the report (§0b AC 35)`() {
        // Only the long run changes under rule 8 here, so one report gives one suggestion.
        val easyWeek = plan(listOf(workout(1, 0, listOf(easyMi(5.0))), workout(5, 6, listOf(longMi(8.0)))))
        val injured = span(SpanKind.INJURED, START.minusDays(3), START.plusDays(3))
        val report = InjuryReport(START.minusDays(1), "sore calf", null)

        val result = RulesEngine.analyse(input(easyWeek).copy(injuryReports = listOf(report), calendarSpans = listOf(injured)))

        val only = result.single()
        assertEquals(RuleIds.rule(8), only.ruleId)
        assertFalse(only.reason.endsWith(CALENDAR_SOURCE))
        assertTrue(formatShortDate(report.startDate.toJavaLocalDate()) in only.reason)
    }

    @Test
    fun `a resolved in-app report never stops an INJURED span that still covers today (§0b AC 35)`() {
        val easyWeek = plan(listOf(workout(1, 0, listOf(easyMi(5.0))), workout(5, 6, listOf(longMi(8.0)))))
        val injured = span(SpanKind.INJURED, START.minusDays(3), START.plusDays(3))
        val resolved = InjuryReport(START.minusDays(2), "sore calf", resolvedOn = START.minusDays(1))

        val result = RulesEngine.analyse(input(easyWeek).copy(injuryReports = listOf(resolved), calendarSpans = listOf(injured)))
        val spanOnly = RulesEngine.analyse(input(easyWeek).copy(calendarSpans = listOf(injured)))

        assertTrue(result.isNotEmpty() && result.all { it.ruleId == RuleIds.rule(8) && it.reason.endsWith(CALENDAR_SOURCE) }, "$result")
        assertEquals(spanOnly, result)
    }

    @Test
    fun `a NORMAL or LIMITED INJURED or SICK span covering today gives no rule 8, a LIMITED one without running does (AC 17)`() {
        val plain = RulesEngine.analyse(mixedInput())
        for (kind in listOf(SpanKind.INJURED, SpanKind.SICK)) {
            for (availability in listOf(Availability.NORMAL, Availability.LIMITED)) {
                val covering = span(kind, START.minusDays(2), START.plusDays(3), availability)
                val result = RulesEngine.analyse(mixedInput().copy(calendarSpans = listOf(covering)))

                // A NORMAL span changes nothing; a LIMITED span's days are limited days, whose Limited cards are its only
                // change (SPEC AC 80, 81, 83).
                if (availability == Availability.LIMITED) {
                    assertTrue(result.any { it.ruleId == RuleIds.LIMITED }, "$kind ${result.keys()}")
                    assertEquals(plain, result.filter { it.ruleId != RuleIds.LIMITED }, "$kind $availability")
                } else {
                    assertEquals(plain, result, "$kind $availability")
                }
            }
            val rideOnly = span(kind, START.minusDays(2), START.plusDays(3), Availability.LIMITED, listOf("Ride"))
            val result = RulesEngine.analyse(mixedInput().copy(calendarSpans = listOf(rideOnly)))
            assertTrue(result.isNotEmpty() && result.all { it.ruleId == RuleIds.rule(8) }, "$kind ${result.keys()}")
        }
        assertTrue(plain.any { it.ruleId != RuleIds.rule(8) })
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(SpanKind::class, names = ["HOLIDAY", "AWAY"])
    fun `an UNAVAILABLE HOLIDAY span or away period covering today gives no rule 8 and only its Away card (§0b AC 38, SPEC AC 61)`(
        kind: SpanKind,
    ) {
        val away = listOf(span(kind, START.minusDays(2), START.plusDays(3)))
        val result = RulesEngine.analyse(mixedInput().copy(calendarSpans = away))

        // Its days are away days, whose Away card is its only change (SPEC AC 61).
        assertEquals(RulesEngine.analyse(mixedInput()), result.filter { it.ruleId != RuleIds.AWAY })
        assertEquals(1, result.count { it.ruleId == RuleIds.AWAY })
    }

    @Test
    fun `a suggestion on a fully encodable workout of a known method is writable (AC 62)`() {
        val card = RulesEngine.analyse(mixedInput()).weekCards().single()

        assertTrue(card.writable)
        assertTrue(card.weekEdits.single { it.workoutId == 1L }.writable)
    }

    @Test
    fun `a suggestion is not writable with a pace-less step, an amount-less step or an unknown method (AC 63)`() {
        val noPace = LeafStep("drill", 60, null, null, null, StepIntensity.ACTIVE)
        val noAmount = LeafStep(StepLabels.EASY, null, null, null, D_BANDS.e, StepIntensity.ACTIVE)
        val plan =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(6.0), noPace)).copy(description = "raw text 1"),
                    workout(2, 1, listOf(easyMi(6.0), noAmount)),
                    workout(3, 2, listOf(easyMi(6.0))),
                    workout(4, 6, listOf(longMi(8.0))),
                ),
            )
        val known = RulesEngine.analyse(input(plan).copy(volumeCeiling = mi(20.0))).weekEdits()

        // The long run is cut to its share of the week too, and is written as the easy run is.
        assertEquals(mapOf(1L to false, 2L to false, 3L to true, 4L to true), known.associate { it.workoutId to it.writable })
        assertEquals("raw text 1", known.first { it.workoutId == 1L }.before.text)

        val unknown = RulesEngine.analyse(input(plan).copy(volumeCeiling = mi(20.0), methodKnown = false))
        assertTrue(unknown.isNotEmpty() && unknown.none { it.writable } && unknown.weekEdits().none { it.writable })
    }

    @Test
    fun `a workout with no or a blank description is advisory, its proposal only previewed (AC 8)`() {
        val readBack = easyMi(6.0).copy(durationSec = 6 * 600)
        val plan =
            plan(
                listOf(
                    workout(1, 0, listOf(readBack)).copy(description = null),
                    workout(2, 1, listOf(easyMi(6.0))).copy(description = null),
                    workout(3, 2, listOf(easyMi(6.0))).copy(description = "  "),
                    workout(4, 6, listOf(longMi(8.0))),
                ),
            )
        val known = RulesEngine.analyse(input(plan).copy(volumeCeiling = mi(20.0))).weekEdits()

        // The long run, written as the app writes it, is cut to its share of the week and can be written.
        assertEquals(mapOf(1L to false, 2L to false, 3L to false, 4L to true), known.associate { it.workoutId to it.writable })
        assertTrue(known.all { it.after.text.isNotBlank() }, known.toString())
    }

    @Test
    fun `a proposal with an amount-less step is not writable, and its marker is never in a write payload (AC 10)`() {
        val noAmount = LeafStep(StepLabels.EASY, null, null, null, D_BANDS.e, StepIntensity.ACTIVE)
        val plan =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(6.0), noAmount)).copy(description = WorkoutEncoder.encode(listOf(easyMi(6.0)))),
                    workout(2, 1, listOf(easyMi(6.0))),
                    workout(3, 2, listOf(easyMi(6.0))),
                    workout(4, 6, listOf(longMi(8.0))),
                ),
            )
        val edits = RulesEngine.analyse(input(plan).copy(volumeCeiling = mi(20.0))).weekEdits()
        val incomplete = edits.single { it.workoutId == 1L }
        val payloads = edits.filter { it.writable }.map { it.after.text }

        assertFalse(incomplete.writable)
        assertTrue(INCOMPLETE_STEP in incomplete.after.text, incomplete.after.text)
        assertTrue(payloads.isNotEmpty() && payloads.none { INCOMPLETE_STEP in it }, "$payloads")
    }

    @Test
    fun `a targeted suggestion diffs title and text line by line, an advisory has no diff but both values (AC 64)`() {
        val strides =
            RepeatBlock(
                6,
                listOf(
                    LeafStep(StepLabels.STRIDES, 20, null, null, D_BANDS.r, StepIntensity.ACTIVE),
                    LeafStep(StepLabels.WALK_BACK, 60, null, null, D_BANDS.rest, StepIntensity.REST),
                ),
            )
        val plan =
            plan(
                listOf(workout(1, 0, listOf(easyMi(6.0), strides)), workout(2, 2, listOf(easyMi(6.0))), workout(3, 6, listOf(longMi(8.0)))),
            )
        // A limited day trims the easy run on its own, a single-workout edit.
        val result = RulesEngine.analyse(input(plan).copy(calendarSpans = listOf(limitedDays(0)), anchorVdot = VDOT))
        val s = result.first { it.targetWorkoutId == 1L }
        val diff = s.diff()
        val before = checkNotNull(s.before)
        val after = checkNotNull(s.after)

        // The diff shows lines without the encoder's default intensity token (SPEC AC 119), and a whole distance with
        // one decimal, as the panes show every amount alike (COORD-3).
        fun shown(text: String) =
            text.lines().map { it.replace(" intensity=active", "").replace(Regex("""(?<= )(\d+)(mi|km)(?= )"""), "$1.0$2") }
        val lines = diff.map { it.text to it.change }
        assertTrue("6x" to Change.SAME in lines)
        assertTrue(shown(WorkoutEncoder.encodeLeaf(easyMi(6.0))).single() to Change.REMOVED in lines)
        assertTrue(shown(WorkoutEncoder.encodeLeaf(afterLeaves(s).first())).single() to Change.ADDED in lines)
        assertEquals(shown("${before.name}\n${before.text}"), diff.filter { it.change != Change.ADDED }.map { it.text })
        assertEquals(shown("${after.name}\n${after.text}"), diff.filter { it.change != Change.REMOVED }.map { it.text })

        val advisory = result.first { it.ruleId == RuleIds.THRESHOLD }
        assertNull(advisory.targetWorkoutId)
        assertTrue(advisory.diff().isEmpty())
        assertNotNull(advisory.currentValue)
        assertNotNull(advisory.proposedValue)
    }

    @Test
    fun `a rejected fingerprint hides its suggestion, and fingerprints ignore today (AC 65)`() {
        val first = RulesEngine.analyse(mixedInput(withWellness = false))
        val shifted = RulesEngine.analyse(mixedInput(withWellness = false).copy(today = START.minusDays(2).toKotlinLocalDate()))

        assertEquals(first.map { it.fingerprint }, shifted.map { it.fingerprint })
        first.forEach { assertTrue(it.fingerprint.startsWith("${it.ruleId}|${it.targetWorkoutId ?: "-"}|")) }

        val rejected = first[1].fingerprint
        val after = RulesEngine.analyse(mixedInput(withWellness = false).copy(rejectedFingerprints = setOf(rejected)))
        assertEquals(first - first[1], after)
    }

    @Test
    fun `a rejected rule 1 suggestion comes back with a new fingerprint when the ceiling changes (AC 66)`() {
        val rejected =
            RulesEngine
                .analyse(mixedInput())
                .filter { it.ruleId == RuleIds.rule(1) }
                .map { it.fingerprint }
                .toSet()
        val same = RulesEngine.analyse(mixedInput().copy(rejectedFingerprints = rejected))
        val lowered = RulesEngine.analyse(mixedInput().copy(rejectedFingerprints = rejected, volumeCeiling = mi(24.0)))

        assertTrue(rejected.isNotEmpty())
        assertTrue(same.none { it.ruleId == RuleIds.rule(1) })
        val back = lowered.filter { it.ruleId == RuleIds.rule(1) }
        assertTrue(back.isNotEmpty() && back.none { it.fingerprint in rejected })
    }

    @Test
    fun `one rule action over 3 workouts gives 3 single-target suggestions sharing a group id (AC 67)`() {
        val plan =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(5.0))),
                    workout(2, 2, listOf(easyMi(5.0))),
                    workout(3, 4, listOf(easyMi(5.0))),
                    workout(4, 6, listOf(longMi(5.0))),
                ),
            )
        val rule1 = RulesEngine.analyse(input(plan).copy(volumeCeiling = mi(15.0))).filter { it.ruleId == RuleIds.rule(1) }

        // One week card covers all three workouts, grouped by its week; the long run is within its share and untouched.
        val card = rule1.single()
        assertNull(card.targetWorkoutId)
        assertEquals(listOf(1L, 2L, 3L), card.weekEdits.map { it.workoutId })
        assertEquals("${RuleIds.rule(1)}|$START", card.groupId)
        assertEquals(SuggestionAction.TrimWeek, card.action)
    }

    // As DtoMapping reads a step back: a distance AND a duration, whichever one the description wrote, so no unit.
    private val sprint = checkNotNull(D_BANDS.r)

    private fun readBack(
        label: String,
        seconds: Int,
        pace: PaceBand,
        intensity: StepIntensity = StepIntensity.ACTIVE,
    ) = LeafStep(label, seconds, seconds / pace.midSecPerMi * METERS_PER_MILE, null, pace, intensity)

    private fun readBackMi(
        label: String,
        miles: Double,
    ) = readBack(label, (miles * D_BANDS.e.midSecPerMi).roundToInt(), D_BANDS.e).copy(distanceM = mi(miles))

    private val hillDescription =
        """
        Keep it conversational.

        - easy 3mi 9:20/mi-9:40/mi Pace intensity=active

        6x
        - hill sprints 10s 6:00/mi-6:30/mi Pace intensity=interval
        - walk back 90s 12:00/mi-14:00/mi Pace intensity=rest

        - easy 1mi 9:20/mi-9:40/mi Pace intensity=active
        """.trimIndent()

    private val hillSteps =
        listOf(
            readBackMi(StepLabels.EASY, 3.0),
            RepeatBlock(
                6,
                listOf(
                    readBack(StepLabels.HILL_SPRINTS, 10, sprint, StepIntensity.INTERVAL),
                    readBack(StepLabels.WALK_BACK, 90, D_BANDS.rest, StepIntensity.REST),
                ),
            ),
            readBackMi(StepLabels.EASY, 1.0),
        )

    private val longDescription =
        """
        - long 10mi 9:00/mi-9:30/mi Pace intensity=active

        4x
        - strides 20s 6:00/mi-6:30/mi Pace intensity=active
        - walk back 60s 12:00/mi-14:00/mi Pace intensity=rest
        """.trimIndent()

    private val longSteps =
        listOf(
            readBackMi(StepLabels.LONG, 10.0),
            RepeatBlock(
                4,
                listOf(
                    readBack(StepLabels.STRIDES, 20, sprint),
                    readBack(StepLabels.WALK_BACK, 60, D_BANDS.rest, StepIntensity.REST),
                ),
            ),
        )

    private fun injured(hillDescription: String): List<Suggestion> {
        val workouts =
            listOf(
                workout(1, 0, hillSteps).copy(description = hillDescription),
                workout(2, 6, longSteps).copy(description = longDescription),
            )
        return RulesEngine.analyse(input(plan(workouts)).copy(injuryReports = listOf(InjuryReport(START, "sore calf", null))))
    }

    @Test
    fun `an edit to a read-back workout rewrites only the edited lines of its description, distance steps staying distance`() {
        val suggestions = injured(hillDescription)
        val hills = suggestions.single { it.targetWorkoutId == 1L }
        val long = suggestions.single { it.targetWorkoutId == 2L }

        assertTrue(hills.writable && long.writable, "$suggestions")
        assertEquals(hillDescription, hills.before?.text)
        assertEquals(
            """
            Keep it conversational.

            - easy 3mi 9:20/mi-9:40/mi Pace intensity=active

            - easy 1mi 9:20/mi-9:40/mi Pace intensity=active
            """.trimIndent(),
            hills.after?.text,
        )
        assertEquals(fingerprint(hills.ruleId, 1L, checkNotNull(hills.after).text, listOf(START.toString(), "2.0 mi")), hills.fingerprint)

        // The long run loses the cut in miles, and its strides keep their lines.
        val longLines = checkNotNull(long.after).text.lines()
        assertTrue(longLines.first().startsWith("- long 7mi "), "$longLines")
        assertTrue(longDescription.lines().drop(1).all { it in longLines }, "$longLines")
        val added = longLines.single { WorkoutClassifier.INJURY_CUT_LABEL in it }
        assertTrue(Regex("""\s1mi\s""").containsMatchIn(added), added)
    }

    @Test
    fun `an edit to a read-back workout whose description does not line up with its steps is advisory`() {
        val handWritten = hillDescription.replace("6x\n", "Six hill sprints:\n")

        val hills = injured(handWritten).single { it.targetWorkoutId == 1L }

        assertFalse(hills.writable)
        assertEquals(handWritten, hills.before?.text)
        assertNotNull(hills.after)
    }

    @Test
    fun `an edit to a workout with pace-less strides is writable (AC 9)`() {
        val strides = "- strides 20s intensity=active"
        val description = longDescription.lines().joinToString("\n") { if (StepLabels.STRIDES in it) strides else it }
        val steps =
            listOf(
                readBackMi(StepLabels.LONG, 10.0),
                RepeatBlock(
                    4,
                    listOf(
                        LeafStep(StepLabels.STRIDES, 20, null, null, null, StepIntensity.ACTIVE),
                        readBack(StepLabels.WALK_BACK, 60, D_BANDS.rest, StepIntensity.REST),
                    ),
                ),
            )
        val workouts = listOf(workout(2, 6, steps).copy(description = description))
        val long =
            RulesEngine
                .analyse(input(plan(workouts)).copy(injuryReports = listOf(InjuryReport(START, "sore calf", null))))
                .single { it.targetWorkoutId == 2L }

        assertTrue(long.writable, "$long")
    }

    @Test
    fun `an edit keeps the workout's own name unless it changes the derived title (AC 6)`() {
        val name = "Track 3 x 1 km"
        // An ACTIVE rep is not the block's work step, so re-pacing it to T leaves the derived title as it was.
        val untitled = workout(1, 9, session(3, iRep().copy(intensity = StepIntensity.ACTIVE)), name)
        val titled = workout(2, 10, session(3, iRep()), name)
        val plan = plan(listOf(untitled, titled, workout(3, 4, session(2, tRep()))))

        val rule4 =
            RulesEngine
                .analyse(input(plan).copy(raceDate = START.plusDays(28).toKotlinLocalDate()))
                .filter { it.ruleId == RuleIds.rule(4) }
                .associateBy { it.targetWorkoutId }

        assertEquals(name, rule4.getValue(1L).after?.name)
        val renamed = checkNotNull(rule4.getValue(2L).after).name
        assertTrue(renamed != name && "Threshold" in renamed, renamed)
    }

    /** The threshold card from [anchor] (VDOT [VDOT] without one), 20 s/mi off the setting, with Run record [settingsId]. */
    private fun thresholdCard(
        anchor: AnchorCandidate?,
        settingsId: Long? = SETTINGS_ID,
        plan: AnalysedPlan? = null,
    ): Suggestion {
        val vdot = anchor?.let(AnchorSelector::anchorVdot) ?: VDOT
        val input =
            input(plan).copy(
                anchorVdot = vdot,
                thresholdPaceSetting = Vdot.paceSecPerMi(vdot, ZonePoint.T) + SETTING_OFFSET_SEC,
                anchor = anchor,
                anchorName = anchor?.activityId?.let { "Parkrun" },
                thresholdSettingsId = settingsId,
            )
        return RulesEngine.analyse(input).single { it.ruleId == RuleIds.THRESHOLD }
    }

    private fun race(
        daysAgo: Long,
        source: AnchorSource = AnchorSource.RACE,
    ) = AnchorCandidate(
        source,
        START.minusDays(daysAgo).toKotlinLocalDate(),
        RACE_GPS_M,
        RACE_SEC,
        if (source ==
            AnchorSource.MANUAL
        ) {
            null
        } else {
            "a1"
        },
    )

    @Test
    fun `the threshold card shows its normalised anchor, VDOT, T pace, the plan's T pace and the setting (§0d AC 87)`() {
        val anchor = race(10)
        val vdot = AnchorSelector.anchorVdot(anchor)
        val t = Vdot.paceSecPerMi(vdot, ZonePoint.T)

        val card = thresholdCard(anchor, plan = plan(listOf(workout(1, 1, session(4, tRep())))))

        assertEquals(
            ThresholdBasis(
                anchorName = "Parkrun",
                anchorDate = START.minusDays(10).toKotlinLocalDate(),
                distanceM = FIVE_K_M,
                timeSec = (RACE_SEC * FIVE_K_M / RACE_GPS_M).roundToInt(),
                vdot = vdot,
                tPaceSecPerMi = t,
                planTPace = D_BANDS.t,
                settingSecPerMi = t + SETTING_OFFSET_SEC,
            ),
            card.threshold,
        )
        assertEquals(SuggestionAction.WriteThreshold(SETTINGS_ID, t, anchor, t + SETTING_OFFSET_SEC), card.action)
        assertTrue(card.writable)
    }

    @Test
    fun `the threshold card's plan T band is the analysed plan's own, none without a plan or T-labelled steps`() {
        val anchor = race(10)

        assertEquals(D_BANDS.t, thresholdCard(anchor, plan = plan(listOf(workout(1, 1, session(4, tRep()))))).threshold?.planTPace)
        assertNull(assertNotNull(thresholdCard(anchor).threshold).planTPace)
        val easyOnly = plan(listOf(workout(1, 1, listOf(easyMi(5.0)))))
        assertNull(assertNotNull(thresholdCard(anchor, plan = easyOnly).threshold).planTPace)
    }

    private val Suggestion.writeSettingsId: Long? get() = (action as? SuggestionAction.WriteThreshold)?.settingsId

    /** The default anchor on [START] when the only effort is a race [daysAgo] days before, as the analysis selects it. */
    private fun selectedRace(daysAgo: Long): AnchorCandidate? {
        val activity =
            RunActivity(
                "a1",
                START.minusDays(daysAgo).atTime(9, 0).toKotlinLocalDateTime(),
                "Run",
                RACE_GPS_M,
                RACE_SEC.toInt(),
                RACE_SEC.toInt(),
                true,
                null,
            )
        return AnchorSelector.defaultAnchor(
            AnchorSelector.candidates(listOf(activity), emptySet(), emptyList(), START.toKotlinLocalDate()),
            START.toKotlinLocalDate(),
        )
    }

    @Test
    fun `the threshold card can be accepted only for a race or marked hard effort within the lookback (§0d AC 91)`() {
        val window = LOOKBACK_WEEKS * 7L

        assertEquals(SETTINGS_ID, thresholdCard(selectedRace(window)).writeSettingsId)
        assertEquals(SETTINGS_ID, thresholdCard(race(10, AnchorSource.HARD_EFFORT)).writeSettingsId)
        // The lookback window is the anchor selection's: a race a day past it is never the card's anchor, so the card
        // offers nothing to write.
        assertNull(selectedRace(window + 1))
        val old = thresholdCard(selectedRace(window + 1))
        assertNull(old.action)
        assertFalse(old.writable)
        val manual = thresholdCard(race(10, AnchorSource.MANUAL))
        assertNotNull(manual.threshold)
        assertNull(manual.action)
        assertFalse(manual.writable)
        assertEquals("Entered by hand", manual.threshold?.anchorName)
    }

    @Test
    fun `without a Run sport-settings record or a known anchor the threshold card stays advisory`() {
        val noRecord = thresholdCard(race(10), settingsId = null)
        assertNull(noRecord.action)
        assertFalse(noRecord.writable)
        val bare = thresholdCard(null)
        assertNull(bare.threshold)
        assertFalse(bare.writable)
    }

    @Test
    fun `move AC 152 a Rule 4 card that rewrites a workout lists each live deviation of it the edit drops, and no other`() {
        val sessions = listOf(workout(1, 2, session(3, iRep())), workout(2, 9, session(3, iRep())), workout(4, 4, session(2, tRep())))
        val w = START.plusDays(9)
        val spacing = AcceptedDeviation(2, w, "Back-to-back hard days", null, "Club night moved")
        val elsewhere = AcceptedDeviation(4, START.plusDays(4), "Limited day", null, "Short lunch run")
        val lapsed = AcceptedDeviation(2, w.plusDays(1), "Limited day", null, "Moved since")
        val base = input(plan(sessions)).copy(raceDate = START.plusDays(28).toKotlinLocalDate())

        fun rule4(deviations: List<AcceptedDeviation>) =
            RulesEngine.analyse(base.copy(acceptedDeviations = deviations)).single { it.ruleId == RuleIds.rule(4) }

        val card = rule4(listOf(spacing, elsewhere, lapsed))
        assertEquals(2L, card.targetWorkoutId)
        assertTrue(card.writable)
        assertEquals(listOf("Dropped accepted deviation: Back-to-back hard days — Club night moved"), card.notes)
        assertEquals(emptyList(), rule4(listOf(elsewhere, lapsed)).notes)
    }

    /** [rule]'s check accepted as a move's deviation for workout [id] on [day], in that day's week. */
    private fun accepted(
        id: Long,
        day: Int,
        rule: Rule,
        label: String = checkNotNull(rule.checkName),
    ): AcceptedDeviation {
        val date = START.plusDays(day.toLong())
        return AcceptedDeviation(id, date, label, mondayOnOrBefore(date), "Accepted for $id")
    }

    private fun AnalysisInput.targets(
        rule: Rule,
        vararg deviations: AcceptedDeviation,
    ) = RulesEngine.analyse(copy(acceptedDeviations = deviations.toList())).filter { it.ruleId == rule.id }.map { it.targetWorkoutId }

    /** The workouts rule 1's week cards change once [deviations] are accepted. */
    private fun AnalysisInput.weekEditIds(vararg deviations: AcceptedDeviation) =
        RulesEngine.analyse(copy(acceptedDeviations = deviations.toList())).weekEditIds()

    @Test
    fun `move AC 120, 125 and 126 an accepted long-run share deviation hides rule 2 for its workout alone, while it applies`() {
        // Weeks 0-3 hold a 6 mi long run over 35%: weeks 1 and 3 are flagged, their long runs 13 and 33.
        val weeks =
            plan(
                (0..4).flatMap { w ->
                    listOf(
                        workout(10L * w + 1, 7 * w + 1, listOf(easyMi(3.0))),
                        workout(10L * w + 2, 7 * w + 3, listOf(easyMi(3.0))),
                        workout(10L * w + 3, 7 * w + 6, listOf(longMi(if (w < 4) 6.0 else 3.0))),
                    )
                },
            )
        val analysis = input(weeks)

        assertEquals(listOf(13L, 33L), analysis.targets(Rule.R2))
        assertEquals(listOf(33L), analysis.targets(Rule.R2, accepted(13, 13, Rule.R2)))
        // Another rule's deviation, or one whose workout has left its date, hides nothing.
        assertEquals(listOf(13L, 33L), analysis.targets(Rule.R2, accepted(13, 13, Rule.R3)))
        assertEquals(listOf(13L, 33L), analysis.targets(Rule.R2, accepted(13, 12, Rule.R2)))
    }

    @Test
    fun `move AC 121 an accepted weekly volume deviation hides rule 1 for the workouts of its week, not another week's`() {
        fun week(w: Int) =
            listOf(
                workout(10L * w + 1, 7 * w, listOf(easyMi(6.0))),
                workout(10L * w + 2, 7 * w + 1, session(2, tRep())),
                workout(10L * w + 3, 7 * w + 2, listOf(easyMi(3.0))),
                workout(10L * w + 4, 7 * w + 6, listOf(longMi(8.0))),
            )
        val weeks = plan(week(0) + week(1))
        val analysis = input(weeks).copy(volumeCeiling = weeks.weekVolume(0) - mi(3.0))

        // Each week's card trims its easy runs and cuts its long run to its share.
        assertEquals(listOf(1L, 3L, 4L, 11L, 13L, 14L), analysis.weekEditIds())
        // Accepted for the long run, it covers its whole week.
        assertEquals(listOf(11L, 13L, 14L), analysis.weekEditIds(accepted(4, 6, Rule.R1)))
    }

    @Test
    fun `move AC 122 an accepted zone-cap or session-count deviation hides that rule for its workout only`() {
        val capped =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(5.0))),
                    workout(2, 1, session(3, tRep())),
                    workout(3, 3, listOf(easyMi(5.0))),
                    workout(4, 6, listOf(longMi(8.0))),
                ),
            )
        assertEquals(listOf(2L), input(capped).targets(Rule.R3))
        assertEquals(emptyList(), input(capped).targets(Rule.R3, accepted(2, 1, Rule.R3)))

        val crowded =
            plan(
                listOf(
                    workout(1, 0, session(2, tRep())),
                    workout(2, 2, session(3, iRep())),
                    workout(3, 4, session(2, tRep())),
                    workout(4, 6, listOf(longMi(8.0))),
                ),
            )
        assertEquals(listOf(2L, 3L), input(crowded).targets(Rule.R6))
        assertEquals(listOf(2L), input(crowded).targets(Rule.R6, accepted(3, 4, Rule.R6)))
        assertEquals(listOf(2L, 3L), input(crowded).targets(Rule.R6, accepted(3, 4, Rule.R3)))
    }

    /** [rule]'s check accepted for the moved session [id] on [day], its rule targeting the workouts [targets] on their days. */
    private fun acceptedFor(
        id: Long,
        day: Int,
        rule: Rule,
        vararg targets: Pair<Long, Int>,
        label: String = checkNotNull(rule.checkName),
    ): AcceptedDeviation =
        accepted(id, day, rule, label).copy(
            targets =
                targets.associate { (target, on) ->
                    target to
                        START.plusDays(on.toLong()).toKotlinLocalDate()
                },
        )

    @Test
    fun `move C COR-2 a deviation accepted for an easy run's move hides rule 2 for the long run its week targets, while both stay`() {
        // Weeks 0-3 hold a 6 mi long run over 35%: weeks 1 and 3 are flagged, their long runs 13 and 33.
        val weeks =
            plan(
                (0..4).flatMap { w ->
                    listOf(
                        workout(10L * w + 1, 7 * w + 1, listOf(easyMi(3.0))),
                        workout(10L * w + 2, 7 * w + 3, listOf(easyMi(3.0))),
                        workout(10L * w + 3, 7 * w + 6, listOf(longMi(if (w < 4) 6.0 else 3.0))),
                    )
                },
            )
        val analysis = input(weeks)
        // Accepted for the move of easy run 21, now on day 15, which left week 1's long run 13 over its share.
        val share = acceptedFor(21, 15, Rule.R2, 13L to 13)

        assertEquals(listOf(33L), analysis.targets(Rule.R2, share))
        // Rule-specific: the same acceptance for rule 3 hides no rule 2 card.
        assertEquals(listOf(13L, 33L), analysis.targets(Rule.R2, acceptedFor(21, 15, Rule.R3, 13L to 13)))
        // It lapses once either workout it involves leaves its date.
        assertEquals(listOf(13L, 33L), analysis.targets(Rule.R2, acceptedFor(21, 16, Rule.R2, 13L to 13)))
        assertEquals(listOf(13L, 33L), analysis.targets(Rule.R2, acceptedFor(21, 15, Rule.R2, 13L to 12)))
    }

    @Test
    fun `move C COR-2 a deviation hides rule 3 for the session and rule 6 for the later session its rule targets, not the moved one`() {
        val capped =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(5.0))),
                    workout(2, 1, session(3, tRep())),
                    workout(3, 3, listOf(easyMi(5.0))),
                    workout(4, 6, listOf(longMi(8.0))),
                ),
            )
        // Easy run 3 moved, raising session 2's zone share.
        assertEquals(emptyList(), input(capped).targets(Rule.R3, acceptedFor(3, 3, Rule.R3, 2L to 1)))
        assertEquals(listOf(2L), input(capped).targets(Rule.R3, acceptedFor(3, 3, Rule.R6, 2L to 1)))

        val crowded =
            plan(
                listOf(
                    workout(1, 0, session(2, tRep())),
                    workout(2, 2, session(3, iRep())),
                    workout(3, 4, session(2, tRep())),
                    workout(4, 6, listOf(longMi(8.0))),
                ),
            )
        // Session 1 moved onto Monday, ahead of the week's others: rule 6 targets the later session 3.
        assertEquals(listOf(2L), input(crowded).targets(Rule.R6, acceptedFor(1, 0, Rule.R6, 3L to 4)))
        assertEquals(listOf(2L, 3L), input(crowded).targets(Rule.R6, acceptedFor(1, 0, Rule.R3, 3L to 4)))
    }

    @Test
    fun `move C COR-3 rule 2 and rule 3 advisories about a workout a live deviation covers are hidden too`() {
        // Week 1's long run 13 holds no top-level easy running to cut, so rule 2 can only advise on it.
        val weeks =
            plan(
                (0..4).flatMap { w ->
                    val long = if (w == 1) listOf(RepeatBlock(2, listOf(longMi(3.0)))) else listOf(longMi(if (w < 4) 6.0 else 3.0))
                    listOf(
                        workout(10L * w + 1, 7 * w + 1, listOf(easyMi(3.0))),
                        workout(10L * w + 2, 7 * w + 3, listOf(easyMi(3.0))),
                        workout(10L * w + 3, 7 * w + 6, long),
                    )
                },
            )

        fun rule2(vararg deviations: AcceptedDeviation) =
            RulesEngine.analyse(input(weeks).copy(acceptedDeviations = deviations.toList())).filter { it.ruleId == Rule.R2.id }
        val advisory = rule2().single { it.targetWorkoutId == null }
        assertTrue("on ${formatShortDate(START.plusDays(13))}" in advisory.reason, advisory.reason)
        assertEquals(listOf(33L), rule2(acceptedFor(21, 15, Rule.R2, 13L to 13)).map { it.targetWorkoutId })
        assertEquals(listOf(33L), rule2(accepted(13, 13, Rule.R2)).map { it.targetWorkoutId })

        // One 4 mi T rep is over the week's T cap whatever the reps, so rule 3 can only advise on session 2.
        val capped =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(5.0))),
                    workout(2, 1, session(1, tRep(4.0))),
                    workout(3, 3, listOf(easyMi(5.0))),
                    workout(4, 6, listOf(longMi(8.0))),
                ),
            )

        fun rule3(vararg deviations: AcceptedDeviation) =
            RulesEngine.analyse(input(capped).copy(acceptedDeviations = deviations.toList())).filter { it.ruleId == Rule.R3.id }
        assertEquals(listOf<Long?>(null), rule3().map { it.targetWorkoutId })
        assertEquals(emptyList(), rule3(accepted(2, 1, Rule.R3)))
        assertEquals(emptyList(), rule3(acceptedFor(3, 3, Rule.R3, 2L to 1)))
        assertEquals(1, rule3(accepted(2, 1, Rule.R6)).size)
    }

    @Test
    fun `move AC 145 and 146 an accepted race taper deviation hides rule 4 for its workout on every analysis, not for another`() {
        val sessions = listOf(workout(1, 2, session(3, iRep())), workout(2, 9, session(3, iRep())), workout(3, 11, session(3, iRep())))
        val analysis = input(plan(sessions)).copy(raceDate = START.plusDays(28).toKotlinLocalDate())
        val taper = accepted(2, 9, Rule.R4, MoveCheck.RACE_TAPER)

        assertEquals(listOf(2L, 3L), analysis.targets(Rule.R4))
        assertEquals(listOf(3L), analysis.targets(Rule.R4, taper))
        // Nothing is used up: the same analysis again hides it again.
        assertEquals(listOf(3L), analysis.targets(Rule.R4, taper))
    }

    private companion object {
        const val INCOMPLETE_STEP = "(step without amount or pace)"
        const val CALENDAR_SOURCE = " (from your intervals.icu calendar)"
        const val SETTINGS_ID = 42L
        const val SETTING_OFFSET_SEC = 20.0

        // A 5K run over 5.06 km by GPS in 28:07.
        const val RACE_GPS_M = 5060.0
        const val RACE_SEC = 1687.0
    }
}
