package com.runningcoach.domain

import java.time.DayOfWeek
import java.time.LocalDate

/**
 * What a plan meant its weeks to be, so the rules and checks judge it by that rather than by its bare volumes (SPEC
 * AC 178–185): its type; a race plan's taper weeks before race week ([TaperShape.weeks]; null in a plan from before
 * they were stored, which [peakWeeksBeforeRace] reads as [TaperShape.LEGACY_WEEKS]) and what its race week runs before
 * the race ([TaperShape.raceWeek], null without a race), whose long-run window the checks hold it to
 * ([HardDays.longRunWindow]); its down weeks (week indexes
 * from the folder start), each with the longest run of the week it
 * replaced, which guards the runs after it as that week did ([replacedLongestRuns], absent from records written before
 * it; a revised plan's also holds, for each week its Away card changed, the longest run the week held before), and that
 * week's volume, which stands for the down week in V_pre ([replacedVolumes], AC 35); the away stretches and dated limited stretches it was built around, and those of the latter whose days carry a
 * cap ([cappedStretches]); its limited weekdays with their caps in seconds (null: none); the cap of each day it holds
 * a run to, in the method's unit ([runCaps], null in a record from before they were stored), which [capsRun] reads; the
 * progression [levels] rule 1 holds it to (AC 218); a realigned plan's layoff (AC 224); and the day it was built or
 * revised from the athlete's fitness ([builtOn], null in a record from before it was stored), after which no earlier
 * layoff is returned from again ([builtAfter]); and a Post-race plan's race day ([recoveryFrom], null for any other
 * plan), whose run-free days before the plan's first day are its prescribed rest too (batch A COR-5).
 */
data class PlanIntent(
    val planType: PlanType = PlanType.RACE,
    val taperWeeks: Int? = null,
    val raceWeek: RaceWeekShape? = null,
    val downWeekIndexes: Set<Int> = emptySet(),
    val replacedLongestRuns: Map<Int, Double> = emptyMap(),
    val replacedVolumes: Map<Int, Double> = emptyMap(),
    val awayStretches: List<DateStretch> = emptyList(),
    val limitedStretches: List<DateStretch> = emptyList(),
    val cappedStretches: List<DateStretch> = emptyList(),
    val limitedWeekdays: Map<DayOfWeek, Int?> = emptyMap(),
    val runCaps: Map<LocalDate, Double>? = null,
    val levels: WeekLevels? = null,
    val realignedLayoff: DateStretch? = null,
    val builtOn: LocalDate? = null,
    val recoveryFrom: LocalDate? = null,
) {
    /** How many weeks before race week a race plan's volume peaks: its taper weeks, then race week. */
    val peakWeeksBeforeRace: Int get() = (taperWeeks ?: TaperShape.LEGACY_WEEKS) + 1

    /**
     * The return window after each away stretch (SPEC AC 31–34). A stretch lying wholly in the lead-in that begins on
     * [startDate] has one only when it is 6 days long, the whole lead-in (AC 213).
     */
    fun returnWindows(startDate: LocalDate?): List<ReturnWindow> =
        awayStretches
            .filterNot { startDate != null && inLeadIn(it, startDate) && it.days < GradedReturn.LAYOFF_MIN_DAYS }
            .mapNotNull(GradedReturn::window)

    /**
     * Whether an easy run of [volume] on [date] is held to a cap, as the generator holds it (SPEC AC 33, 34, 51, 58): its
     * day has a cap in [runCaps] and the run is still within it, give or take the rounding tolerance in [unit], so a run
     * edited past its cap is judged as any other. Its week's long-run share counts it as a run fewer
     * ([TrainingMethod.longRunPassesShare]).
     */
    fun capsRun(
        date: LocalDate,
        volume: Double,
        startDate: LocalDate?,
        unit: VolumeUnit,
    ): Boolean {
        val caps = runCaps ?: return cappedOn(date, startDate)
        return caps[date]?.let { volume <= it + ProgressionRule.roundingTolerance(unit) } == true
    }

    /**
     * Whether [date] is held to a cap, for a record that stored no cap amounts: a limited weekday with a cap, a capped
     * dated limited day, or a day of a halves or thirds return window after an away stretch (the plan starting on
     * [startDate]).
     */
    private fun cappedOn(
        date: LocalDate,
        startDate: LocalDate?,
    ): Boolean =
        limitedWeekdays[date.dayOfWeek] != null ||
            cappedStretches.any { date in it.first..it.last } ||
            returnWindows(startDate).any { GradedReturn.share(it, date) != null }

    /**
     * The week indexes, from [folderStart], holding a day of an away stretch or its return window, which rule 2 leaves
     * out (SPEC AC 223).
     */
    fun awayWeekIndexes(
        folderStart: LocalDate,
        startDate: LocalDate?,
    ): Set<Int> = weekIndexes(folderStart, awayStretches + returnWindows(startDate).map { DateStretch(it.first, it.last) })

    /**
     * The week indexes, from [folderStart], holding a day of an away stretch, a limited stretch or a return window: the
     * weeks built around time away, which the generator's own checks, down-week placement (AC 96) and the rules all
     * leave out. A weekday-limited date is none of these (AC 233).
     */
    fun heldWeekIndexes(
        folderStart: LocalDate,
        startDate: LocalDate?,
    ): Set<Int> = awayWeekIndexes(folderStart, startDate) + weekIndexes(folderStart, limitedStretches)

    /**
     * The week indexes, from [folderStart], the rules leave out of their week-to-week comparisons (SPEC AC 180–182): each
     * down week and the week after it, and every [heldWeekIndexes] week.
     */
    fun exemptWeekIndexes(
        folderStart: LocalDate,
        startDate: LocalDate?,
    ): Set<Int> = downWeekIndexes + downWeekIndexes.map { it + 1 } + heldWeekIndexes(folderStart, startDate)

    /**
     * Whether this plan was realigned around [layoff] (SPEC AC 235): the layoff its record stores, from the same first
     * day, runs through [layoff]'s last. It runs through the Accept day, which the realigned plan leaves unplanned, so the
     * layoff stays the same whether the athlete rested that day or not.
     */
    fun realignedAround(layoff: DateStretch): Boolean = realignedLayoff?.let { it.first == layoff.first && layoff.last <= it.last } == true

    /**
     * Whether this plan was built after [layoff] ended (user feedback 2026-12-05): its last day is before yesterday, so a
     * day before [today] followed it unmissed, and before [builtOn], so the plan was built from the fitness the layoff
     * left and has nothing to return from. Missed stretches stop at yesterday, so a layoff through yesterday may still
     * be running and is not, whatever [builtOn]; nor is one running on to the build day or past it, or any layoff for a
     * record without [builtOn].
     */
    fun builtAfter(
        layoff: DateStretch,
        today: LocalDate,
    ): Boolean = layoff.last < today.minusDays(1) && builtOn?.let { layoff.last < it } == true

    companion object {
        val NONE = PlanIntent()

        /** The week indexes, from [folderStart], holding a day of any of [stretches]; none before it. */
        private fun weekIndexes(
            folderStart: LocalDate,
            stretches: List<DateStretch>,
        ): Set<Int> =
            stretches
                .flatMap { weekIndexFrom(folderStart, it.first)..weekIndexFrom(folderStart, it.last) }
                .filter { it >= 0 }
                .toSet()

        /** Whether [stretch] lies wholly in the partial week from a non-Monday [startDate] to its Sunday. */
        private fun inLeadIn(
            stretch: DateStretch,
            startDate: LocalDate,
        ): Boolean {
            val fullWeek1 = mondayOnOrBefore(startDate).plusWeeks(1)
            return startDate != mondayOnOrBefore(startDate) && stretch.first >= startDate && stretch.last < fullWeek1
        }
    }
}

/**
 * A plan's progression level before full week 1 ([beforeWeek1]) and of each full week ([weeks]), in its method's unit.
 * A revised plan whose lead-in is the rest of a calendar week the replaced plan held to a level stores that level as
 * [leadIn], which its lead-in is held to whole, rising from [beforeLeadIn] (SPEC AC 219–221); without one a lead-in is
 * held to full week 1's level for the runs it has.
 */
data class WeekLevels(
    val beforeWeek1: Double,
    val weeks: List<Double>,
    val leadIn: Double? = null,
    val beforeLeadIn: Double? = null,
)
