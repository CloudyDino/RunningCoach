package com.runningcoach.domain

import com.runningcoach.app.DtoMapping
import com.runningcoach.domain.rules.CalendarRules
import com.runningcoach.testing.IcuText
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.afterLeaves
import com.runningcoach.testing.weekCards
import com.runningcoach.testing.weekEditIds
import com.runningcoach.testing.weekEdits
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.plus
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinLocalDateTime
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Calendar workouts that are not part of a plan, as an outside AI tool puts a week of them on the calendar, read as an
 * ad-hoc schedule and checked against the athlete's recent running (DOMAIN "Calendar workouts"). Synthetic athlete only.
 */
class CalendarWorkoutsTest {
    private val today = PlanFixtures.TODAY
    private val method = DanielsMethod()
    private val bands = method.bands(VDOT)
    private val nextMonday = mondayOnOrBefore(today).plusWeeks(1)

    @Test
    fun workoutsLeftFromAReplacedPlanRemainFixedCalendarLoad() {
        val replacedPlanWorkout =
            event(302, day(DayOfWeek.THURSDAY), "Easy Run", easy(5.0))
                .copy(planFolderId = 77, planWorkoutId = 1)
        val loose = event(303, day(DayOfWeek.FRIDAY), "Easy Run", easy(5.0))

        val schedule =
            CalendarWorkouts.schedule(
                listOf(replacedPlanWorkout, loose),
                today.toKotlinLocalDate(),
                today.plusDays(14).toKotlinLocalDate(),
                emptySet(),
                method,
                bands,
                DistanceUnit.KM,
            )

        assertNotNull(schedule)
        assertTrue(replacedPlanWorkout.id in schedule.fixed)
        assertTrue(replacedPlanWorkout.id !in schedule.loose)
        assertTrue(loose.id in schedule.loose)
    }

    @Test
    fun `a reasonable AI-style week within the athlete's recent running gets no suggestions`() {
        val (schedule, suggestions) = analyse(reasonableWeek())

        assertEquals(5, schedule.upcoming)
        assertEquals(emptyList(), schedule.unreadable)
        assertEquals(setOf(0), schedule.wholeWeeks)
        assertEquals(emptyList(), suggestions.map { it.reason })
    }

    @Test
    fun `T6 a week far above the recent 40 km has every loose easy run trimmed, down to the rule 1 limit`() {
        val week =
            reasonableWeek() +
                listOf(event(20, day(DayOfWeek.MONDAY), "Easy Run", easy(10.0)), event(21, day(DayOfWeek.FRIDAY), "Easy Run", easy(8.0)))

        val (schedule, suggestions) = analyse(week)
        val card = suggestions.weekCards().single()
        val trims = card.weekEdits

        assertEquals(setOf(1L, 3L, 4L, 20L, 21L), trims.map { it.workoutId }.toSet())
        assertTrue(card.writable && card.calendarWorkout, "$card")
        assertEquals(SuggestionAction.TrimWeek, card.action)
        assertTrue(trims.all { it.writable && it.kind == WorkoutKind.EASY }, "$trims")
        // The week with the card accepted: the trimmed runs as proposed, the session and long run untouched.
        val untouched =
            schedule.plan.workouts
                .filter { it.workout.id in setOf(2L, 5L) }
                .sumOf { it.volume }
        val after = trims.sumOf { it.volumeAfter } + untouched
        // 40 km held, then one rise: a step of one mile per weekly run, 7 runs.
        val limit = HISTORY_KM * 1000 + 7 * METERS_PER_MILE
        assertTrue(after <= limit + ProgressionRule.roundingTolerance(VolumeUnit.DISTANCE_M), "$after over $limit")
        assertTrue(after >= limit - trims.size * ROUNDING_M, "$after cut too far below $limit")
    }

    @Test
    fun `T7 a long run past the recent longest run plus one step is shortened to that limit, once`() {
        val week = reasonableWeek().filterNot { it.id == 5L } + event(5, day(DayOfWeek.SUNDAY), "Long Run", easy(20.0, "Long"))

        val suggestions = analyse(week).second

        // The week is over its limit too: its card cuts the run to the per-run limit first, and no card of its own, or
        // rule 2's, edits it again.
        assertEquals(emptyList(), suggestions.filter { it.targetWorkoutId == 5L })
        val card = suggestions.weekCards().single()
        val cut = card.weekEdits.single { it.workoutId == 5L }
        assertTrue(cut.writable && card.writable, card.reason)
        assertTrue("First runs over the single-run limit are cut to it." in card.reason, card.reason)
        // The 12 km recent longest run plus one mile, rounded down to a tenth of a kilometre.
        val limit = RECENT_LONGEST_KM * 1000 + METERS_PER_MILE
        assertTrue(cut.volumeAfter in (limit - ROUNDING_M)..limit, "${cut.volumeAfter}")
    }

    @Test
    fun `T7 a run past the per-run limit whose easy running cannot take the cut gets rule 1's advisory`() {
        val progression = "- Long 3km ${bands.e.wireText(
            DistanceUnit.KM,
        )} Pace\n- T 14km ${checkNotNull(bands.t).wireText(DistanceUnit.KM)} Pace"
        val week = reasonableWeek().filterNot { it.id == 5L } + event(5, day(DayOfWeek.SUNDAY), "Progression Run", progression)

        val advisory = analyse(week).second.single { it.ruleId == RuleIds.rule(1) && "longer than" in it.reason }

        assertNull(advisory.targetWorkoutId)
        assertTrue(!advisory.writable && advisory.calendarWorkout)
    }

    @Test
    fun `LC-2 three rising long runs are each shortened to one step above the run before as shortened`() {
        // A recent longest run of 10 km, then long runs of 14, 16 and 17 km in three weeks.
        val weeks =
            listOf(14.0, 16.0, 17.0).flatMapIndexed { w, long ->
                val monday = nextMonday.plusWeeks(w.toLong())
                listOf(1 to 8.0, 2 to 8.0, 3 to 6.0, 5 to 8.0).map { (d, km) ->
                    event(100L + 10 * w + d, monday.plusDays(d.toLong()), "Easy Run", easy(km))
                } +
                    event(200L + w, monday.plusDays(6), "Long Run", easy(long, "Long"))
            }

        val cuts = longRunCuts(analyse(weeks, history = history(longKm = 10)).second)

        assertEquals(listOf(200L, 201L, 202L), cuts.keys.toList())
        cuts.values.forEachIndexed { w, after ->
            val limit = 10_000 + (w + 1) * METERS_PER_MILE
            assertTrue(after in (limit - ROUNDING_M)..limit, "week $w: $after vs $limit")
        }
    }

    @Test
    fun `RR-5 a week with no long run banks no step, so the next long run steps up from the last one as shortened`() {
        // Long runs of 14 km, none, then 17 km: chained from the 11.6 km cut, not 10 km plus three steps.
        val longs = listOf(14.0, null, 17.0)
        val weeks =
            longs.flatMapIndexed { w, long ->
                val monday = nextMonday.plusWeeks(w.toLong())
                listOf(1 to 8.0, 2 to 8.0, 3 to 6.0, 5 to 8.0).map { (d, km) ->
                    event(100L + 10 * w + d, monday.plusDays(d.toLong()), "Easy Run", easy(km))
                } +
                    listOfNotNull(long?.let { event(200L + w, monday.plusDays(6), "Long Run", easy(it, "Long")) })
            }

        val cuts = longRunCuts(analyse(weeks, history = history(longKm = 10)).second)

        assertEquals(listOf(200L, 202L), cuts.keys.toList())
        val limit = 10_000 + 2 * METERS_PER_MILE
        assertTrue(cuts.getValue(202L) in (limit - ROUNDING_M)..limit, "${cuts[202L]} vs $limit")
    }

    @Test
    fun `RR-3 a 10-day list from a Monday covers two whole weeks, its sparse second one judged with its empty days as rest`() {
        val first = reasonableWeek()
        // The second week's Monday holds two runs, so its four runs are held to the long-run share.
        val second =
            listOf(0 to easy(3.0), 0 to easy(3.0), 1 to easy(3.0), 2 to easy(12.0, "Long"))
                .mapIndexed { n, (d, text) -> event(60L + n, nextMonday.plusWeeks(1).plusDays(d.toLong()), "Run", text) }

        val (schedule, suggestions) = analyse(first + second)

        assertEquals(
            DateStretch(nextMonday.toKotlinLocalDate(), nextMonday.plusDays(13).toKotlinLocalDate()),
            CalendarWorkouts.span(
                day(DayOfWeek.TUESDAY).toKotlinLocalDate(),
                nextMonday.plusDays(9).toKotlinLocalDate(),
                today.toKotlinLocalDate(),
            ),
        )
        assertEquals(setOf(0, 1), schedule.wholeWeeks)
        assertEquals(63L, suggestions.single { it.ruleId == RuleIds.rule(2) }.targetWorkoutId)
    }

    @Test
    fun `LC-1 a list starting on a Thursday leaves its partial first week unjudged for volume and share, and unused as a baseline`() {
        val thursday = today.plusDays(1)
        val partial =
            listOf(
                event(1, thursday, "Easy Run", easy(6.0)),
                event(6, thursday.plusDays(1), "Easy Run", easy(4.0)),
                event(2, thursday.plusDays(2), "Easy Run", easy(5.0)),
                event(3, thursday.plusDays(3), "Long Run", easy(14.0, "Long")),
            )

        // A 29 km partial week of four runs whose long run is half of it; with no runs on record the first whole week
        // sets the level, not that partial one.
        val (schedule, suggestions) = analyse(partial + reasonableWeek(), today = thursday, history = emptyList())

        assertEquals(setOf(1), schedule.wholeWeeks)
        assertTrue(
            suggestions.none { it.ruleId == RuleIds.rule(2) || it.ruleId == RuleIds.rule(1) },
            suggestions.joinToString { it.reason },
        )
    }

    @Test
    fun `LC-1 a next-7-days list from Thursday to Wednesday judges neither of its partial weeks`() {
        val thursday = today.plusDays(1)
        val days = listOf(0 to easy(6.0), 1 to easy(8.0), 2 to easy(5.0), 3 to easy(14.0, "Long"), 5 to easy(6.0), 6 to session(5.0))
        val list = days.map { (d, text) -> event(10L + d, thursday.plusDays(d.toLong()), "Run", text) }

        val (schedule, suggestions) = analyse(list, today = thursday)

        assertEquals(emptySet(), schedule.wholeWeeks)
        assertEquals(
            CalendarWorkouts.span(thursday.toKotlinLocalDate(), thursday.plusDays(6).toKotlinLocalDate(), thursday.toKotlinLocalDate()),
            DateStretch(thursday.toKotlinLocalDate(), thursday.plusDays(6).toKotlinLocalDate()),
        )
        assertTrue(suggestions.none { it.ruleId == RuleIds.rule(2) }, suggestions.joinToString { it.reason })
    }

    @Test
    fun `LC-1 a week holding a workout that could not be read is not judged for volume or share`() {
        val week =
            reasonableWeek() +
                listOf(event(20, day(DayOfWeek.MONDAY), "Easy Run", easy(15.0)), event(30, day(DayOfWeek.FRIDAY), "Fartlek", "By feel."))

        val (schedule, suggestions) = analyse(week)

        assertEquals(emptySet(), schedule.wholeWeeks)
        assertTrue(suggestions.none { it.change == ProposedChange.TRIM }, suggestions.joinToString { it.reason })
    }

    @Test
    fun `LC-3 beside a plan week already over its limit, a loose run is cut only by what it adds`() {
        // The plan's own week holds 56 km against the 52 km its rule 1 allows; the loose Monday run adds 5 km.
        val plan =
            listOf(1 to easy(10.0), 2 to session(6.0), 3 to easy(8.0), 4 to easy(4.0), 5 to easy(8.0), 6 to easy(16.0, "Long"))
                .map { (d, text) ->
                    event(
                        300L + d,
                        nextMonday.plusDays(d.toLong()),
                        "Plan run",
                        text,
                    ).copy(planFolderId = PLAN_FOLDER, planWorkoutId = d.toLong())
                }
        val loose = event(40, nextMonday, "Easy Run", easy(5.0))

        val suggestions = analyse(plan + loose, withPlan = true, planLimits = mapOf(nextMonday to 52_000.0)).second

        val trim = suggestions.single { it.ruleId == RuleIds.rule(1) }
        // Only the loose run is cut, and only to the 3 km floor: the rest of what it adds is left for the athlete.
        assertEquals(listOf(40L), trim.weekEdits.map { it.workoutId })
        assertEquals(3_000.0, trim.weekEdits.single().volumeAfter, 1e-6)
        assertTrue("61.0 km scheduled, 5.0 km over the 56.0 km your plan already holds that week" in trim.reason, trim.reason)
        assertTrue("That still leaves 3.0 km over" in trim.reason, trim.reason)
        assertTrue(suggestions.all { it.targetWorkoutId == null || it.targetWorkoutId == 40L })
    }

    @Test
    fun `T4 rule 2 shortens a long run over its share in a week of four runs, and leaves a week of three alone`() {
        val four =
            listOf(1 to easy(5.0), 3 to easy(5.0), 5 to easy(5.0), 6 to easy(13.0, "Long"))
                .map { (d, text) -> event(50L + d, nextMonday.plusDays(d.toLong()), "Run", text) }
        val three = four.filterNot { it.id == 53L }
        val shareMet = four.map { if (it.id == 56L) event(56, it.date.toJavaLocalDate(), "Run", easy(6.0, "Long")) else it }

        val share = analyse(four).second.single { it.ruleId == RuleIds.rule(2) }

        assertEquals(56L, share.targetWorkoutId)
        assertEquals(ProposedChange.SHORTEN, share.change)
        assertTrue(share.writable, share.reason)
        assertTrue(analyse(three).second.none { it.ruleId == RuleIds.rule(2) })
        assertTrue(analyse(shareMet).second.none { it.ruleId == RuleIds.rule(2) })
    }

    @Test
    fun `T4 rule 0 eases the loose runs after a layoff, and not with running on record`() {
        // The runs on record stop 16 days before today.
        val gapped = history().filter { it.startDateLocal.date < today.minusDays(16).toKotlinLocalDate() }

        val layoff = analyse(reasonableWeek(), history = gapped).second.filter { it.ruleId == RuleIds.rule(0) }

        assertTrue(layoff.any { it.targetWorkoutId != null && it.calendarWorkout }, layoff.joinToString { it.reason })
        assertTrue(analyse(reasonableWeek()).second.none { it.ruleId == RuleIds.rule(0) })
    }

    @Test
    fun `T4 a limited day gets the Limited card, an unavailable one an advisory, and an open injury silences all but rule 8`() {
        val saturday = day(DayOfWeek.SATURDAY)
        val limited = CalendarSpan(-1, SpanKind.AWAY, saturday, saturday, "", "Trip", Availability.LIMITED, capSec = 1800)
        val away = limited.copy(availability = Availability.UNAVAILABLE, capSec = null)
        val injury = InjuryReport(today.minusDays(1), "Sore calf", resolvedOn = null)

        val capped = analyse(reasonableWeek(), spans = listOf(limited)).second
        val advisory = analyse(reasonableWeek(), spans = listOf(away)).second.single { it.ruleId == RuleIds.AWAY }
        val injured = analyse(reasonableWeek(), reports = listOf(injury)).second

        assertEquals(4L, capped.single { it.ruleId == RuleIds.LIMITED }.targetWorkoutId)
        assertTrue(capped.none { it.ruleId == RuleIds.AWAY })
        assertTrue(!advisory.writable && formatShortDate(saturday) in advisory.reason, advisory.reason)
        assertTrue(injured.isNotEmpty() && injured.all { it.ruleId == RuleIds.rule(8) }, injured.joinToString { it.ruleId })
    }

    @Test
    fun `T5 back-to-back sessions turn the later one into easy running of the same duration at the easy band`() {
        val week = reasonableWeek().filterNot { it.id == 3L } + event(3, day(DayOfWeek.THURSDAY), "Threshold Run", session(4.0))

        val (schedule, suggestions) = analyse(week)
        val hard = suggestions.single { it.ruleId == RuleIds.HARD_DAYS }

        assertEquals(3L, hard.targetWorkoutId)
        assertEquals(ProposedChange.RUN_EASY, hard.change)
        assertTrue(hard.writable, hard.reason)
        val leaf = hard.after?.steps?.single() as LeafStep
        assertEquals(bands.e, leaf.pace)
        val planned =
            schedule.plan.workouts
                .single { it.workout.id == 3L }
                .zoneTimeSec.values
                .sum()
        assertEquals(planned, leaf.volume(VolumeUnit.TIME_SEC), 1.0)
    }

    @Test
    fun `T5 a loose session before a plan's session is the one eased, and across a week boundary too`() {
        val planWed = event(300, day(DayOfWeek.WEDNESDAY), "Plan tempo", session(5.0)).copy(planFolderId = PLAN_FOLDER, planWorkoutId = 1)
        val looseTue = event(41, day(DayOfWeek.TUESDAY), "Hills", session(3.0))
        val sundayLong = event(42, day(DayOfWeek.SUNDAY), "Long Run", easy(12.0, "Long"))
        val mondaySession = event(43, day(DayOfWeek.MONDAY).plusWeeks(1), "Tempo", session(4.0))

        assertEquals(
            listOf(41L),
            analyse(listOf(planWed, looseTue), withPlan = true)
                .second
                .filter {
                    it.ruleId == RuleIds.HARD_DAYS
                }.map { it.targetWorkoutId },
        )
        assertEquals(
            listOf(43L),
            analyse(listOf(sundayLong, mondaySession))
                .second
                .filter {
                    it.ruleId == RuleIds.HARD_DAYS
                }.map { it.targetWorkoutId },
        )
    }

    @Test
    fun `races are hard days, never load, a session after one is eased, and a long run beside one gets an advisory`() {
        val saturday = day(DayOfWeek.SATURDAY)
        val race = CalendarEvent(60, CalendarEvent.RACE_A, saturday.toKotlinLocalDate(), "Club 10K", null, null, type = "Run")
        val sundaySession = event(61, saturday.plusDays(1), "Tempo", session(4.0))
        val sundayLong = event(62, saturday.plusDays(1), "Long Run", easy(12.0, "Long"))

        val (schedule, eased) = analyse(listOf(race, sundaySession))
        val moved = analyse(listOf(race, sundayLong)).second.single { it.ruleId == RuleIds.HARD_DAYS }

        assertEquals(mapOf(saturday.toKotlinLocalDate() to "Club 10K"), schedule.races)
        assertTrue(schedule.plan.workouts.none { it.date == saturday.toKotlinLocalDate() })
        assertEquals(61L, eased.single { it.ruleId == RuleIds.HARD_DAYS }.targetWorkoutId)
        assertTrue("the race Club 10K" in moved.reason && !moved.writable, moved.reason)
    }

    @Test
    fun `T12 a loose WORKOUT named a race counts as load and as a hard day but is never edited`() {
        val race = event(70, day(DayOfWeek.SATURDAY), "Parkrun Race", "- Race 5km 3:30/km-3:40/km Pace")
        val friday = event(71, day(DayOfWeek.FRIDAY), "Tempo", session(4.0))

        val (schedule, suggestions) = analyse(reasonableWeek().filterNot { it.id == 4L } + race + friday)

        assertTrue(70L !in schedule.loose && 70L in schedule.fixed)
        assertEquals(
            WorkoutKind.RACE,
            schedule.plan.workouts
                .single { it.workout.id == 70L }
                .kind,
        )
        assertTrue(suggestions.none { it.targetWorkoutId == 70L }, suggestions.joinToString { it.reason })
        // The Friday session before the race eases; the Sunday long run after it is asked to move.
        assertEquals(listOf(71L), suggestions.filter { it.ruleId == RuleIds.HARD_DAYS }.mapNotNull { it.targetWorkoutId })
        val move = suggestions.single { it.ruleId == RuleIds.HARD_DAYS && it.targetWorkoutId == null }
        assertTrue("Long Run" in move.reason && "the race Parkrun Race" in move.reason && !move.writable, move.reason)
    }

    @Test
    fun `RR-2 a WORKOUT on a race event's day is the race, whatever its name, counted as a race and never edited`() {
        val sunday = day(DayOfWeek.SUNDAY)
        val race = CalendarEvent(90, CalendarEvent.RACE_A, sunday.toKotlinLocalDate(), "Chicago Marathon", null, null, type = "Run")
        val marathon = event(91, sunday, "Chicago Marathon", "- 42.2km 4:45/km Pace")
        val week = reasonableWeek().filterNot { it.id == 5L } + race + marathon

        val (schedule, suggestions) = analyse(week, vdot = null, history = history(longKm = 32))

        assertEquals(
            WorkoutKind.RACE,
            schedule.plan.workouts
                .single { it.workout.id == 91L }
                .kind,
        )
        assertTrue(91L !in schedule.loose && 91L in schedule.fixed)
        assertTrue(
            suggestions.none { it.targetWorkoutId == 91L || "Chicago Marathon is" in it.reason },
            suggestions.joinToString { it.reason },
        )
    }

    @Test
    fun `T8 a step faster than its band beyond the tolerance is re-paced, and one within it is not`() {
        val e = bands.e.fastSecPerMi.roundToInt()
        val inside = "- Easy 5mi ${formatPace(e - 3.0)}/mi-${formatPace(e + 40.0)}/mi Pace"
        val outside = "- Easy 5mi ${formatPace(e - 8.0)}/mi-${formatPace(e + 40.0)}/mi Pace"
        val at = { text: String -> reasonableWeek().filterNot { it.id == 1L } + event(1, day(DayOfWeek.TUESDAY), "Easy Run", text) }

        assertTrue(analyse(at(inside)).second.none { it.ruleId == RuleIds.PACE })
        assertEquals(1L, analyse(at(outside)).second.single { it.ruleId == RuleIds.PACE }.targetWorkoutId)
        // Without a current fitness the paces are not judged.
        assertTrue(analyse(at(outside), vdot = null).second.none { it.ruleId == RuleIds.PACE })
    }

    @Test
    fun `RR-1 a single pace is judged and quoted as stated, so one at the easy band's edge is not flagged`() {
        // The easy band's fast edge, slower than 8:20/mi, where 1% of the pace is more than the 5 s/mi tolerance.
        val edge = "- Easy 10km ${formatPace(bands.e.fastSecPerMi * 1000 / METERS_PER_MILE)}/km Pace"
        val at = { text: String -> reasonableWeek().filterNot { it.id == 1L } + event(1, day(DayOfWeek.TUESDAY), "Easy Run", text) }

        assertTrue(bands.e.fastSecPerMi * DtoMapping.SINGLE_PACE_SPREAD > CalendarRules.PACE_TOLERANCE_SEC_PER_MI)
        assertTrue(analyse(at(edge)).second.none { it.ruleId == RuleIds.PACE }, edge)
        val fast = analyse(at("- Easy 10km 4:30/km Pace")).second.single { it.ruleId == RuleIds.PACE }
        assertTrue("asks for 4:30/km," in fast.reason, fast.reason)
    }

    @Test
    fun `T8 an unlabelled step is judged against the fastest band, a repeat's leaf is re-paced in place, and the reason gives the unit`() {
        val t = checkNotNull(bands.t).wireText(DistanceUnit.KM)
        val i = checkNotNull(bands.i)
        val tooFastI = PaceBand(i.fastSecPerMi - 15, i.slowSecPerMi - 15).wireText(DistanceUnit.KM)
        val unlabelled = event(2, day(DayOfWeek.WEDNESDAY), "Tempo Run", "- 5km $t Pace")
        val repeats =
            event(2, day(DayOfWeek.WEDNESDAY), "Intervals", "5x\n- I 1km $tooFastI Pace\n- Jog 3m 15:00/mi-20:00/mi Pace intensity=rest")
        val week = { w: CalendarEvent -> reasonableWeek().filterNot { it.id == 2L } + w }

        assertTrue(analyse(week(unlabelled)).second.none { it.ruleId == RuleIds.PACE })
        val repaced = analyse(week(repeats)).second.single { it.ruleId == RuleIds.PACE }
        val block = repaced.after?.steps?.single() as RepeatBlock
        assertEquals(5, block.reps)
        assertEquals(i, block.steps.first().pace)
        assertTrue("faster than your current interval pace of ${i.wireText(DistanceUnit.KM)} (VDOT 45.0)" in repaced.reason, repaced.reason)

        val miles = analyse(week(repeats), unit = DistanceUnit.MI).second.single { it.ruleId == RuleIds.PACE }
        assertTrue("faster than your current interval pace of ${i.wireText(DistanceUnit.MI)}" in miles.reason, miles.reason)
    }

    @Test
    fun `T9 a run written in miles keeps its miles when re-paced`() {
        val fast = "- Easy 5mi 7:00/mi-7:20/mi Pace"
        val week = reasonableWeek().filterNot { it.id == 1L } + event(1, day(DayOfWeek.TUESDAY), "Easy Run", fast)

        val pace = analyse(week, unit = DistanceUnit.MI).second.single { it.ruleId == RuleIds.PACE }

        assertEquals("- Easy 5mi ${bands.e.wireText(DistanceUnit.MI)} Pace intensity=active", pace.after?.text)
        assertTrue("asks for 7:00/mi" in pace.reason, pace.reason)
    }

    @Test
    fun `a single pace target reads as a band either side of it, and a trim keeps it as written`() {
        val single = "- Easy 10km 6:00/km Pace"
        val week =
            reasonableWeek() + event(20, day(DayOfWeek.MONDAY), "Easy Run", single) +
                event(21, day(DayOfWeek.FRIDAY), "Easy Run", easy(8.0))

        val (schedule, suggestions) = analyse(week)

        val pace =
            schedule.plan.workouts
                .single { it.workout.id == 20L }
                .workout.doc
                ?.leaves()
                ?.single()
                ?.pace
        val perMi = 360 * METERS_PER_MILE / 1000
        assertEquals(perMi * (1 - DtoMapping.SINGLE_PACE_SPREAD), checkNotNull(pace).fastSecPerMi, 1e-9)
        assertEquals(perMi * (1 + DtoMapping.SINGLE_PACE_SPREAD), pace.slowSecPerMi, 1e-9)
        val trim = suggestions.weekEdits().single { it.workoutId == 20L }
        assertTrue(trim.writable, "$trim")
        assertTrue(trim.after.text.matches(Regex("""- Easy \d+(\.\d+)?km 6:00/km Pace intensity=active""")), trim.after.text)
    }

    @Test
    fun `T10 with no runs on record there is no rule 1 level or per-run limit to judge a single week by`() {
        val suggestions =
            analyse(
                reasonableWeek().filterNot { it.id == 5L } + event(5, day(DayOfWeek.SUNDAY), "Long Run", easy(20.0, "Long")),
                history = emptyList(),
            ).second

        assertTrue(suggestions.none { it.ruleId == RuleIds.rule(1) }, suggestions.joinToString { it.reason })
    }

    @Test
    fun `T10 over two weeks only the week that jumps is trimmed`() {
        val second = reasonableWeek().map { it.copy(id = it.id + 10, date = it.date.plus(1, DateTimeUnit.WEEK)) }
        val jump =
            second +
                listOf(
                    event(30, day(DayOfWeek.MONDAY).plusWeeks(1), "Easy Run", easy(10.0)),
                    event(31, day(DayOfWeek.FRIDAY).plusWeeks(1), "Easy Run", easy(8.0)),
                )

        val cards = analyse(reasonableWeek() + jump).second.weekCards()

        assertEquals(listOf("${RuleIds.rule(1)}|${nextMonday.plusWeeks(1)}"), cards.map { it.groupId })
        val trims = cards.single().weekEdits
        assertTrue(trims.isNotEmpty())
        assertTrue(trims.all { it.date >= nextMonday.plusWeeks(1).toKotlinLocalDate() }, trims.joinToString { "${it.date}" })
    }

    @Test
    fun `T10 a loose run earlier this week counts as a hard day but is never targeted`() {
        val yesterdayLong = event(80, today.minusDays(1), "Long Run", easy(12.0, "Long"))
        val todaySession = event(81, today, "Tempo", session(4.0))

        val (schedule, suggestions) = analyse(listOf(yesterdayLong, todaySession))

        assertEquals(mondayOnOrBefore(today).toKotlinLocalDate(), schedule.plan.folder.startDate)
        assertEquals(listOf(81L), suggestions.filter { it.ruleId == RuleIds.HARD_DAYS }.map { it.targetWorkoutId })
        assertTrue(suggestions.none { it.targetWorkoutId == 80L })
    }

    @Test
    fun `T10 a list starting two weeks out is dated from its own Monday`() {
        val later = reasonableWeek().map { it.copy(date = it.date.plus(1, DateTimeUnit.WEEK)) }

        val (schedule, suggestions) = analyse(later)

        assertEquals(nextMonday.plusWeeks(1).toKotlinLocalDate(), schedule.plan.folder.startDate)
        assertEquals(emptyList(), suggestions.map { it.reason })
    }

    @Test
    fun `an easy run with no pace target, as by heart rate, is never rewritten, so its trim is advisory`() {
        val week =
            reasonableWeek() +
                listOf(event(20, day(DayOfWeek.MONDAY), "Easy Run", "- Easy 10km"), event(21, day(DayOfWeek.FRIDAY), "Easy Run", easy(8.0)))

        val card = analyse(week).second.weekCards().single()
        val trims = card.weekEdits

        assertTrue(trims.any { it.workoutId == 20L && !it.writable }, "$trims")
        assertTrue(trims.any { it.workoutId == 21L && it.writable }, "$trims")
        // The card still writes the runs it can, and lists the other for the athlete to make.
        assertTrue(card.writable, "$card")
        assertTrue(card.planDiff.any { it.proposed?.endsWith(", yourself)") == true }, "${card.planDiff}")
    }

    @Test
    fun `a workout whose steps cannot be read is reported and skipped, never guessed at, and notes, races and rides are not read`() {
        val unread = event(30, day(DayOfWeek.FRIDAY), "Fartlek", "Run by feel for 40 minutes with surges.")
        val noAmount =
            event(
                31,
                day(DayOfWeek.MONDAY),
                "Strides",
                null,
            ).copy(doc = WorkoutDoc(listOf(LeafStep("strides", null, null, null, null, StepIntensity.ACTIVE))))
        val others =
            listOf(
                event(32, day(DayOfWeek.FRIDAY), "Bike", easy(30.0), type = "Ride"),
                event(33, day(DayOfWeek.SATURDAY), "Club 10K", null).copy(category = CalendarEvent.RACE_A),
                event(34, day(DayOfWeek.MONDAY), "Stretch", "Mobility").copy(category = "NOTE"),
            )

        val (schedule, suggestions) = analyse(reasonableWeek() + unread + noAmount + others)

        assertEquals(listOf(30L, 31L), schedule.unreadable.map { it.id }.sorted())
        assertEquals(7, schedule.upcoming)
        assertTrue(schedule.plan.workouts.none { it.workout.id in setOf(30L, 31L, 32L, 33L, 34L) })
        // The race is a hard day next to the Sunday long run, which it asks to move; nothing else is suggested.
        assertEquals(listOf(RuleIds.HARD_DAYS), suggestions.map { it.ruleId })
    }

    @Test
    fun `beside an applied plan its workouts count as load and only the loose ones are ever edited`() {
        val plan = reasonableWeek().map { it.copy(id = it.id + 100, planFolderId = PLAN_FOLDER, planWorkoutId = it.id) }
        val loose =
            listOf(
                event(40, day(DayOfWeek.MONDAY), "Easy Run", easy(10.0)),
                event(41, day(DayOfWeek.THURSDAY), "Track Session", session(5.0)),
            )

        val (schedule, suggestions) = analyse(plan + loose, withPlan = true)

        assertEquals(setOf(40L, 41L), schedule.loose)
        assertEquals(plan.map { it.id }.toSet(), schedule.fixed)
        suggestions.forEach {
            assertTrue(
                it.calendarWorkout && (it.targetWorkoutId == null || it.targetWorkoutId in schedule.loose),
                "$it",
            )
        }
        assertEquals(41L, suggestions.single { it.ruleId == RuleIds.HARD_DAYS }.targetWorkoutId)
        val edited = suggestions.weekEditIds()
        assertEquals(listOf(40L, 41L), edited)
        val byId = suggestions.weekEdits().associateBy { it.workoutId }
        // The loose easy run goes to its 3 km floor first; the session gives the rest, keeping its 5 km of tempo and at
        // least a mile of warm-up and cool-down.
        assertEquals(3000.0, byId.getValue(40L).volumeAfter, 1e-6)
        val session = byId.getValue(41L)
        assertEquals(6700.0, session.volumeAfter, 1e-6)
        assertTrue(session.afterLeaves().filter { it.label != "Tempo" }.sumOf { checkNotNull(it.distanceM) } >= METERS_PER_MILE)
        assertEquals(5000.0, session.afterLeaves().single { it.label == "Tempo" }.distanceM)
    }

    @Test
    fun `a calendar event with steps alone has no text to rewrite exactly, so its edit is advisory`() {
        val week =
            reasonableWeek().filterNot { it.id == 1L } +
                event(1, day(DayOfWeek.TUESDAY), "Easy Run", "- Easy 8km 4:30/km-4:40/km Pace").copy(description = null)

        val pace = analyse(week).second.single { it.ruleId == RuleIds.PACE }

        assertTrue(!pace.writable, pace.reason)
        assertEquals(RulesEngine.CALENDAR_UNWRITABLE, pace.advisoryReason)
    }

    @Test
    fun `no loose workout from today means no schedule`() {
        val past = event(50, today.minusDays(1), "Easy Run", easy(8.0))
        val linked = event(51, today.plusDays(1), "Easy Run", easy(8.0)).copy(planFolderId = PLAN_FOLDER, planWorkoutId = 9)
        val moved = event(52, today.plusDays(2), "Easy Run", easy(8.0))

        assertNull(
            CalendarWorkouts.schedule(
                listOf(past, linked, moved),
                today.toKotlinLocalDate(),
                today.plusDays(366).toKotlinLocalDate(),
                setOf(52L),
                method,
                bands,
                DistanceUnit.KM,
            ),
        )
        assertNotNull(
            CalendarWorkouts.schedule(
                listOf(moved),
                today.toKotlinLocalDate(),
                today.plusDays(366).toKotlinLocalDate(),
                emptySet(),
                method,
                bands,
                DistanceUnit.KM,
            ),
        )
    }

    /**
     * Each long run rule 1 shortens, by its own per-run card or by its week's card, by id, with its volume after: a week
     * over its limit cuts its runs past the per-run limit to it on its card.
     */
    private fun longRunCuts(suggestions: List<Suggestion>): Map<Long, Double> =
        (
            suggestions
                .filter { it.ruleId == RuleIds.rule(1) && it.change == ProposedChange.SHORTEN }
                .associate { checkNotNull(it.targetWorkoutId) to checkNotNull(it.afterVolume) } +
                suggestions.weekEdits().filter { it.kind == WorkoutKind.LONG }.associate { it.workoutId to it.volumeAfter }
        ).toSortedMap()

    /** An AI tool's week: easy runs, a tempo session on Wednesday and a 13 km long run on Sunday, 44 km in all. */
    private fun reasonableWeek(): List<CalendarEvent> =
        listOf(
            event(1, day(DayOfWeek.TUESDAY), "Easy Run", "Easy, conversational.\n\n${easy(8.0)}"),
            event(2, day(DayOfWeek.WEDNESDAY), "Tempo Run", session(5.0)),
            event(3, day(DayOfWeek.THURSDAY), "Easy Run", easy(6.0)),
            event(4, day(DayOfWeek.SATURDAY), "Easy Run", easy(8.0)),
            event(5, day(DayOfWeek.SUNDAY), "Long Run", easy(13.0, "Long")),
        )

    private fun easy(
        km: Double,
        label: String = "Easy",
    ) = "- $label ${formatDecimal(km)}km ${bands.e.wireText(DistanceUnit.KM)} Pace"

    /** A warm-up, [km] of tempo at the T band, and a cool-down, as an outside tool labels them. */
    private fun session(km: Double) =
        "- Warm up 2km ${bands.e.wireText(DistanceUnit.KM)} Pace\n" +
            "- Tempo ${formatDecimal(km)}km ${checkNotNull(bands.t).wireText(DistanceUnit.KM)} Pace\n" +
            "- Cool down 2km ${bands.e.wireText(DistanceUnit.KM)} Pace"

    private fun day(weekday: DayOfWeek): LocalDate = nextMonday.with(weekday)

    private fun event(
        id: Long,
        date: LocalDate,
        name: String,
        text: String?,
        type: String = "Run",
    ) = CalendarEvent(
        id,
        CalendarEvent.WORKOUT,
        date.toKotlinLocalDate(),
        name,
        null,
        null,
        description = text,
        type = type,
        doc = text?.let { DtoMapping.doc(IcuText.docDto(it, bothAmounts = true), singlePaces = true) },
    )

    /** Six weeks of [HISTORY_KM] km: 6, 8, 6 and 8 km easy and a [longKm] km long run on Sunday, from the week before [until]'s. */
    private fun history(
        longKm: Int = RECENT_LONGEST_KM,
        until: LocalDate = today,
    ): List<RunActivity> =
        (1..HISTORY_WEEKS).flatMap { w ->
            val monday = mondayOnOrBefore(until).minusWeeks(w.toLong())
            listOf(1 to 6.0, 2 to 8.0, 3 to 6.0, 5 to 8.0, 6 to longKm.toDouble()).map { (day, km) ->
                run(monday.plusDays(day.toLong()), km)
            }
        }

    private fun run(
        date: LocalDate,
        km: Double,
    ) = RunActivity(
        "r$date",
        date.atTime(7, 0).toKotlinLocalDateTime(),
        "Run",
        km * 1000,
        (km * EASY_SEC_PER_KM).toInt(),
        (km * EASY_SEC_PER_KM).toInt(),
        false,
        null,
    )

    private fun analyse(
        events: List<CalendarEvent>,
        today: LocalDate = this.today,
        history: List<RunActivity> = history(until = today),
        spans: List<CalendarSpan> = emptyList(),
        reports: List<InjuryReport> = emptyList(),
        vdot: Double? = VDOT,
        withPlan: Boolean = false,
        planLimits: Map<LocalDate, Double> = emptyMap(),
        unit: DistanceUnit = DistanceUnit.KM,
        spikeBaselineKm: Double? = 100.0,
    ): Pair<CalendarSchedule, List<Suggestion>> {
        val schedule =
            checkNotNull(
                CalendarWorkouts.schedule(
                    events,
                    today.toKotlinLocalDate(),
                    today.plusDays(366).toKotlinLocalDate(),
                    emptySet(),
                    method,
                    vdot?.let(method::bands),
                    unit,
                ),
            )
        val activitiesFrom = mondayOnOrBefore(today).minusWeeks(HISTORY_WEEKS.toLong())
        val basis =
            Analytics.volumeBasis(history, today.toKotlinLocalDate(), VolumeUnit.DISTANCE_M, emptyList(), emptyList())
        val spikeHistory =
            spikeBaselineKm?.let { RunVolume(today.minusDays(1).toKotlinLocalDate(), it * 1000) }?.let { listOf(it) }.orEmpty()
        val historyInput =
            AnalysisInput(
                today = today.toKotlinLocalDate(),
                plan = null,
                methodKnown = true,
                runsPerWeek = 1,
                volumeCeiling = null,
                activities = history,
                activitiesFrom = activitiesFrom.toKotlinLocalDate(),
                wellness = emptyList(),
                injuryReports = reports,
                anchorVdot = vdot,
                thresholdPaceSetting = null,
                raceDate = null,
                completedWorkouts = emptyList(),
                rejectedFingerprints = emptySet(),
                calendarSpans = spans,
                athleteBasis = basis.copy(recentRuns = basis.recentRuns + spikeHistory),
            )
        return schedule to
            RulesEngine.analyseCalendar(
                schedule.analysisInput(historyInput, null, planLimits.mapKeys { it.key.toKotlinLocalDate() }),
                withPlan,
            )
    }

    private companion object {
        const val VDOT = 45.0
        const val HISTORY_WEEKS = 6
        const val HISTORY_KM = 40
        const val RECENT_LONGEST_KM = 12
        const val EASY_SEC_PER_KM = 340
        const val PLAN_FOLDER = 7L

        // A tenth of a kilometre: what a shortened run is rounded down to.
        const val ROUNDING_M = 100.0
    }
}
