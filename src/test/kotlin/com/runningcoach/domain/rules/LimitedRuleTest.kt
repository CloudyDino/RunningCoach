package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.ProposedChange
import com.runningcoach.domain.RuleFixtures.D_BANDS
import com.runningcoach.domain.RuleFixtures.START
import com.runningcoach.domain.RuleFixtures.afterLeaves
import com.runningcoach.domain.RuleFixtures.easyMi
import com.runningcoach.domain.RuleFixtures.input
import com.runningcoach.domain.RuleFixtures.longMi
import com.runningcoach.domain.RuleFixtures.mi
import com.runningcoach.domain.RuleFixtures.plan
import com.runningcoach.domain.RuleFixtures.session
import com.runningcoach.domain.RuleFixtures.tRep
import com.runningcoach.domain.RuleFixtures.workout
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutKind
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// Limited-day caps, in seconds.
private const val HALF_HOUR = 1800
private const val HOUR = 3600

class LimitedRuleTest {
    // Week 1, analysed on its Monday: easy 4 mi Monday, a T session Tuesday, easy 6 mi Thursday, easy 5 mi Saturday and
    // a 10 mi long run Sunday, then a race the next Saturday.
    private val today = START.plusDays(7)
    private val raceDate = START.plusDays(19)
    private val week =
        plan(
            listOf(
                workout(106, 6, listOf(easyMi(9.0))),
                workout(107, 7, listOf(easyMi(4.0))),
                workout(108, 8, session(3, tRep())),
                workout(110, 10, listOf(easyMi(6.0))),
                workout(112, 12, listOf(easyMi(5.0))),
                workout(113, 13, listOf(longMi(10.0))),
                workout(119, 19, listOf(easyMi(6.2, StepLabels.RACE))),
            ),
            raceDate = raceDate,
        )

    /** A day's cap converted at the slow edge of the plan's E band, floored to 0.1 mi (SPEC AC 51). */
    private fun cap(sec: Int) =
        ProgressionRule.capVolume(sec, VolumeUnit.DISTANCE_M, D_BANDS.e.slowSecPerMi, DistanceUnit.MI) *
            ProgressionRule.roundingUnit(VolumeUnit.DISTANCE_M, DistanceUnit.MI)

    private fun limited(
        day: Int,
        capSec: Int? = null,
        availability: Availability = Availability.LIMITED,
    ) = CalendarSpan(-1, SpanKind.AWAY, START.plusDays(day.toLong()), START.plusDays(day.toLong()), "", null, availability, capSec)

    private fun cards(
        vararg spans: CalendarSpan,
        on: LocalDate = today,
        plan: AnalysedPlan = week,
    ): List<Suggestion> =
        RulesEngine
            .analyse(
                input(plan, on).copy(calendarSpans = spans.toList(), raceDate = raceDate.toKotlinLocalDate()),
            ).filter { it.ruleId == RuleIds.LIMITED }

    private fun Suggestion.easyVolume(): Double {
        val step = afterLeaves(this).single()
        assertEquals(StepLabels.EASY, step.label)
        assertEquals(D_BANDS.e, step.pace)
        return checkNotNull(step.distanceM)
    }

    @Test
    fun `a long run or session on a limited day is one easy step, the least of its volume, cap and largest other easy run (AC 80)`() {
        // Tuesday's session at a 30 min cap: 2.8 mi, under Thursday's 6 mi.
        val session = cards(limited(8, HALF_HOUR)).single()
        assertEquals(108L, session.targetWorkoutId)
        assertEquals(WorkoutKind.QUALITY, session.targetKind)
        assertEquals(cap(HALF_HOUR), session.easyVolume(), 1e-6)
        assertEquals(ProposedChange.EASE, session.change)
        assertEquals(SuggestionAction.WorkoutEdit, session.action)
        assertTrue(session.writable)

        // Sunday's long run: at a 60 min cap, 5.6 mi; with no cap, Thursday's 6 mi, the week's largest other easy run.
        assertEquals(cap(HOUR), cards(limited(13, HOUR)).single().easyVolume(), 1e-6)
        assertEquals(mi(6.0), cards(limited(13)).single().easyVolume(), 1e-6)
        // A cap above both leaves the largest other easy run.
        assertEquals(mi(6.0), cards(limited(13, 2 * HOUR)).single().easyVolume(), 1e-6)
    }

    @Test
    fun `a session smaller than the cap and the week's other easy runs keeps its own volume as one easy step (AC 80)`() {
        // Tuesday's session, under Thursday's 6 mi: with no cap, and under a 2-hour cap.
        val own = week.workouts.single { it.workout.id == 108L }.volume
        assertTrue(own < mi(6.0) && own < cap(2 * HOUR), "$own")

        assertEquals(own, cards(limited(8)).single().easyVolume(), 1e-6)
        assertEquals(own, cards(limited(8, 2 * HOUR)).single().easyVolume(), 1e-6)
    }

    @Test
    fun `an easy run exactly at a limited day's cap gets no card, one just over it does (AC 81)`() {
        val atCap = { extra: Double ->
            plan(
                week.workouts.map { it.workout } + workout(111, 11, listOf(easyMi(cap(HALF_HOUR) / METERS_PER_MILE + extra))),
                raceDate = raceDate,
            )
        }

        assertTrue(cards(limited(11, HALF_HOUR), plan = atCap(0.0)).isEmpty())
        assertEquals(111L, cards(limited(11, HALF_HOUR), plan = atCap(0.1)).single().targetWorkoutId)
    }

    @Test
    fun `an easy run over a limited day's cap is shortened to it, one at or under it or without a cap gets no card (AC 81)`() {
        val thursday = cards(limited(10, HALF_HOUR)).single()
        assertEquals(ProposedChange.SHORTEN, thursday.change)
        assertEquals(cap(HALF_HOUR), checkNotNull(thursday.afterVolume), 1e-6)

        // Today's run counts; at 4 mi it is under a 60 min cap's 5.6 mi.
        assertEquals(1, cards(limited(7, HALF_HOUR)).size)
        assertTrue(cards(limited(7, HOUR)).isEmpty())
        assertTrue(cards(limited(10)).isEmpty())
        // Yesterday's run is past.
        assertTrue(cards(limited(6, HALF_HOUR)).isEmpty())
    }

    @Test
    fun `the race on a limited day and a NORMAL or UNAVAILABLE span give no Limited card (AC 80, 83)`() {
        assertTrue(cards(limited(19, HALF_HOUR)).isEmpty())
        assertTrue(cards(limited(13, HALF_HOUR, Availability.NORMAL)).isEmpty())
        assertTrue(cards(limited(13, HALF_HOUR, Availability.UNAVAILABLE)).isEmpty())
        // A Ride-only limited span is an away day (AC 12).
        val rideOnly = limited(13, HALF_HOUR).copy(canTrainSports = listOf("Ride"))
        assertTrue(cards(rideOnly).isEmpty())
    }
}
