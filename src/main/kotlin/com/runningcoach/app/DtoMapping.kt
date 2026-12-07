package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.ActivityDetailDto
import com.runningcoach.data.ActivityDto
import com.runningcoach.data.AthleteDto
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.DateRangeRecord
import com.runningcoach.data.EventDto
import com.runningcoach.data.FolderDto
import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.InjuryReportRecord
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.data.PaceTargetDto
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.ProgressionBasisRecord
import com.runningcoach.data.SportSettingsDto
import com.runningcoach.data.StepDto
import com.runningcoach.data.StretchRecord
import com.runningcoach.data.WeekLevelsRecord
import com.runningcoach.data.WellnessDto
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.data.WorkoutDto
import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.ActivityInterval
import com.runningcoach.domain.Availabilities
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.DayAvailability
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.GoalBeforeLayoff
import com.runningcoach.domain.GoalUpdate
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_KM
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.ManualRaceResult
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.PlanGoal
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.WeekLevels
import com.runningcoach.domain.WellnessRecord
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.methodFor
import com.runningcoach.domain.schedule
import com.runningcoach.domain.stretchesOf
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt

/** Maps intervals.icu DTOs and stored preference records to the plain domain types the rules, classifier and verifier read. */
object DtoMapping {
    /**
     * A pace target's units as intervals.icu states them, `secs/` and a distance, as in `secs/mi`, `secs/km`,
     * `secs/100m`, `secs/400m`, `secs/500m` or `secs/100y` (batch B COR-2): an optional count, then the unit.
     */
    private val PACE_UNITS = Regex("""^secs?/(\d+(?:\.\d+)?)?\s*(km|mi|m|y|yd)$""", RegexOption.IGNORE_CASE)

    /** Metres in each distance a pace target's units may name. */
    private val PACE_UNIT_METRES =
        mapOf("km" to METERS_PER_KM, "mi" to METERS_PER_MILE, "m" to 1.0, "y" to METERS_PER_YARD, "yd" to METERS_PER_YARD)

    /** Metres in a yard. */
    private const val METERS_PER_YARD = 0.9144

    /** The sport-settings type whose threshold pace is the athlete's running threshold. */
    private const val RUN_SPORT_TYPE = "Run"

    /** The word in a heart-rate zone's name that marks it as the threshold zone. */
    private const val THRESHOLD_ZONE_WORD = "threshold"

    /** A distance this close to a whole 100 m was written in km by the encoder; anything else in miles. */
    private const val KM_GRID_M = 100.0
    private const val KM_GRID_TOLERANCE_M = 0.5

    /** `YYYY-MM-DD` prefix of a `start_date_local` timestamp. */
    private const val DATE_LENGTH = 10

    /** `day_of_week` values, ISO Monday through Sunday. */
    private val ISO_DAYS_OF_WEEK = DayOfWeek.MONDAY.value..DayOfWeek.SUNDAY.value

    /** The one `day_of_week` outside ISO that a 0 = Sunday numbering would send. */
    private const val SUNDAY_FROM_ZERO = 0

    /** [dto] with the recorded intervals of [detail]; an interval without `elapsed_time` is dropped. */
    fun activity(
        dto: ActivityDto,
        detail: ActivityDetailDto?,
    ): RunActivity =
        RunActivity(
            id = dto.id,
            startDateLocal = LocalDateTime.parse(dto.startDateLocal),
            type = dto.type,
            distanceM = dto.distance,
            movingTimeSec = dto.movingTime,
            elapsedTimeSec = dto.elapsedTime,
            race = dto.race ?: false,
            pairedEventId = dto.pairedEventId,
            intervals = intervals(detail),
            name = dto.name,
            averageHeartrate = dto.averageHeartrate,
        )

    /** [detail]'s recorded intervals; an interval without `elapsed_time` is dropped. */
    fun intervals(detail: ActivityDetailDto?): List<ActivityInterval> =
        detail?.icuIntervals.orEmpty().mapNotNull { interval ->
            interval.elapsedTime?.let { ActivityInterval(interval.type.orEmpty(), it, interval.distance ?: 0.0) }
        }

    /** One day of wellness data, dated by the record's `id`. */
    fun wellness(dto: WellnessDto): WellnessRecord = WellnessRecord(date(dto.date), dto.values)

    /** A calendar event dated by its `start_date_local` through its last covered day; a missing name is empty. */
    fun event(dto: EventDto): CalendarEvent {
        val date = date(dto.startDateLocal)
        return CalendarEvent(
            id = dto.id,
            category = dto.category,
            date = date,
            name = dto.name.orEmpty(),
            planFolderId = dto.planFolderId,
            planWorkoutId = dto.planWorkoutId,
            lastDate = EventSpans.lastCoveredDay(date, dto.endDateLocal),
            description = dto.description,
            trainingAvailability = dto.trainingAvailability,
            maxTrainingTimeSec = dto.maxTrainingTime,
            canTrainSports = dto.canTrainSports,
            type = dto.type,
            distanceM = dto.distance,
            distanceTargetM = dto.distanceTarget,
            doc = doc(dto.workoutDoc, singlePaces = true),
        )
    }

    /**
     * The athlete's standing availability on each of the 7 weekdays, resolved as a span's is (AC 10, 12, 13); a weekday
     * the list leaves out, or a null list, is NORMAL. [log], the session's diagnostic log, gets one line for any entries
     * ignored for a missing or unknown [weekday].
     */
    fun weekdayAvailability(
        athlete: AthleteDto,
        log: (String) -> Unit,
    ): Map<DayOfWeek, DayAvailability> {
        val entries = athlete.trainingAvailability.orEmpty()
        val listed =
            entries
                .mapNotNull { entry ->
                    weekday(entry.dayOfWeek)?.let { day ->
                        val availability = Availabilities.effective(Availabilities.parse(entry.trainingAvailability), entry.canTrainSports)
                        day to Availabilities.day(availability, entry.maxTrainingTime)
                    }
                }.toMap()
        val ignored = entries.filter { weekday(it.dayOfWeek) == null }.map { it.dayOfWeek }
        if (ignored.isNotEmpty()) log("training_availability: ignored day_of_week $ignored, not 0 to 7")
        return DayOfWeek.entries.associateWith { listed[it] ?: DayAvailability.NORMAL }
    }

    /**
     * `day_of_week` as a weekday: ISO 1 = Monday … 7 = Sunday, and 0 = Sunday too, as the numbering is unverified
     * (docs/DOMAIN.md, "Trap: `day_of_week`'s numbering is unstated"); null for any other value.
     */
    private fun weekday(dayOfWeek: Int?): DayOfWeek? =
        when {
            dayOfWeek == SUNDAY_FROM_ZERO -> DayOfWeek.SUNDAY
            dayOfWeek != null && dayOfWeek in ISO_DAYS_OF_WEEK -> DayOfWeek.of(dayOfWeek)
            else -> null
        }

    /** A plan folder; its start date is null when intervals.icu stores none. */
    fun folder(dto: FolderDto): FolderSnapshot = FolderSnapshot(dto.id, dto.name, dto.startDateLocal?.let(::date))

    /** A folder workout; [WorkoutDto.folderId] is always set on workouts listed by folder. */
    fun workout(dto: WorkoutDto): PlanWorkout =
        PlanWorkout(
            id = dto.id,
            folderId = requireNotNull(dto.folderId) { "Workout ${dto.id} has no folder_id" },
            day = dto.day ?: 0,
            name = dto.name.orEmpty(),
            description = dto.description,
            doc = doc(dto.workoutDoc),
        )

    /**
     * The server-parsed steps of a workout; the doc's own `distance` total is not mapped, volume comes from the steps.
     * With [singlePaces], as for a calendar event (DOMAIN "Calendar workouts"), a pace target given as one
     * value is read too ([pace]); a plan's folder workouts are read as before, such a target unread.
     */
    fun doc(
        dto: WorkoutDocDto?,
        singlePaces: Boolean = false,
    ): WorkoutDoc? = dto?.let { WorkoutDoc(it.steps.map { step -> node(step, singlePaces) }) }

    /** The athlete's first sport-settings record that covers `Run`: the one whose threshold pace is theirs for running. */
    fun runSportSettings(athlete: AthleteDto): SportSettingsDto? = runSportSettings(athlete.sportSettings)

    /** The first of [records] that covers `Run`, as `GET /sport-settings` or the athlete's profile lists them. */
    fun runSportSettings(records: List<SportSettingsDto>): SportSettingsDto? = records.firstOrNull { RUN_SPORT_TYPE in it.types }

    /** The athlete's running threshold pace in sec/mi, from [runSportSettings]. */
    fun thresholdPaceSecPerMi(athlete: AthleteDto): Double? = runSportSettings(athlete)?.let(::thresholdPaceSecPerMi)

    /** [record]'s threshold pace in sec/mi; null when it has none. */
    fun thresholdPaceSecPerMi(record: SportSettingsDto): Double? = record.thresholdPace?.takeIf { it > 0 }?.let { METERS_PER_MILE / it }

    /**
     * The floor in bpm of the first of [record]'s heart-rate zones named for threshold (intervals.icu's `SubThreshold` by
     * default): one above the top of the zone below it. Null without zones, names or such a zone above the lowest.
     */
    fun thresholdHrFloor(record: SportSettingsDto): Double? {
        val tops = record.hrZones ?: return null
        val zone = record.hrZoneNames?.indexOfFirst { it.contains(THRESHOLD_ZONE_WORD, ignoreCase = true) } ?: return null
        return tops.getOrNull(zone - 1)?.let { it + 1.0 }
    }

    /** A race result the user entered, as stored in the preferences. */
    fun manualRace(r: ManualRaceRecord): ManualRaceResult = ManualRaceResult(LocalDate.parse(r.date), r.distanceMeters, r.timeSeconds)

    /** A plan's progression basis as its record stores it. */
    fun progressionBasis(r: ProgressionBasisRecord): ProgressionBasis =
        ProgressionBasis(r.currentVolume, r.establishedVolume, r.recentInjury, r.recentLongestRun, r.currentVolumeEdited)

    fun goalBeforeLayoff(r: GoalBeforeLayoffRecord): GoalBeforeLayoff {
        val start = LocalDate.parse(r.layoffStart)
        return GoalBeforeLayoff(start, r.goalTimeSec, r.layoffLast?.let(LocalDate::parse) ?: start)
    }

    fun goalBeforeLayoffRecord(g: GoalBeforeLayoff): GoalBeforeLayoffRecord =
        GoalBeforeLayoffRecord(g.layoffStart.toString(), g.goalSec, g.layoffLast.toString())

    /** [basis] as a record stores it; null without a current volume, which rule 1 then takes from the athlete's basis. */
    fun progressionBasisRecord(basis: ProgressionBasis): ProgressionBasisRecord? =
        basis.currentVolume?.let {
            ProgressionBasisRecord(it, basis.establishedVolume, basis.recentInjury, basis.recentLongestRun, basis.currentVolumeEdited)
        }

    /** An injury report as stored in the preferences; it is active while `resolvedOn` is unset. */
    fun injuryReport(r: InjuryReportRecord): InjuryReport =
        InjuryReport(LocalDate.parse(r.startDate), r.note, r.resolvedOn?.let(LocalDate::parse))

    /**
     * The record of [plan] written to folder [folderId] for [athleteId] under [ownerId] (SPEC AC 131, 185): its spec's
     * request values, basis, past-year peak and goal, and its intent. A Race plan stores its goal race and a Post-race plan the race it
     * recovers from, with its V_race; a Base or Maintenance plan stores no race. [revisedFrom] names the folder a revised
     * plan replaces.
     */
    fun planRecord(
        plan: GeneratedPlan,
        folderId: Long,
        ownerId: String,
        athleteId: String,
        revisedFrom: Long? = null,
    ): PlanRecord {
        val spec = plan.spec
        val intent = plan.intent
        val (raceDate, raceDistanceM) =
            when (val goal = spec.goal) {
                is PlanGoal.Race -> goal.date to goal.distanceM
                is PlanGoal.PostRace -> goal.race.raceDate to goal.race.raceDistanceM
                is PlanGoal.Base, PlanGoal.Maintenance -> null to null
            }
        return PlanRecord(
            folderId = folderId,
            ownerId = ownerId,
            athleteId = athleteId,
            method = spec.method.id.name,
            raceDate = raceDate?.toString(),
            raceDistanceMeters = raceDistanceM,
            requestedStartDate = spec.startDate.toString(),
            runsPerWeek = spec.runsPerWeek,
            peakCeiling = spec.volumeCeiling,
            basis = progressionBasisRecord(spec.basis),
            goalTimeSec = spec.goalTimeSec,
            origin = PlanOrigin.GENERATED,
            downWeekEvery = spec.downWeekEvery,
            runDays = schedule(spec).runDays.map { it.name },
            longRunDay = spec.longRunDay.name,
            revisedFrom = revisedFrom,
            postRaceVolume = spec.currentVolume.takeIf { spec.goal is PlanGoal.PostRace },
            // 0.0 for no past-year peak, so the record still says it was stored (too-hard COR-1).
            buildPeakWeek = spec.basis.peakWeek ?: 0.0,
            pacesEstimated = spec.anchorEstimated,
            // Miles stay unstated, as in every record written before units were stored (QA-6).
            distanceUnit = spec.distanceUnit.takeIf { it != DistanceUnit.MI }?.name,
            // Generated in running distance, walks counting none (QA-24); a record without it predates that (COR-1).
            walksCounted = false,
        ).withIntent(intent, spec.availability.limitedSpans())
    }

    /**
     * This record storing [intent], [planIntent]'s inverse (SPEC AC 185, 224): its plan type, taper weeks, down weeks, the volumes
     * and longest runs of the weeks they replaced, its away stretches and the [limitedSpans] its limited stretches are,
     * each with its cap, its limited weekdays, run caps, levels, realigned layoff and build day.
     */
    fun PlanRecord.withIntent(
        intent: PlanIntent,
        limitedSpans: List<Pair<DateStretch, Int?>>,
    ): PlanRecord =
        copy(
            planType = intent.planType.name,
            taperWeeks = intent.taperWeeks,
            downWeekIndexes = intent.downWeekIndexes.sorted(),
            replacedLongestRuns = intent.replacedLongestRuns,
            replacedVolumes = intent.replacedVolumes,
            stretches =
                intent.awayStretches.map { stretchRecord(it, Availability.UNAVAILABLE, null) } +
                    limitedSpans.map { (dates, capSec) -> stretchRecord(dates, Availability.LIMITED, capSec) },
            limitedWeekdays = intent.limitedWeekdays.mapKeys { it.key.name },
            runCaps = intent.runCaps?.mapKeys { it.key.toString() },
            levels = intent.levels?.let(::weekLevelsRecord),
            realignedLayoff = intent.realignedLayoff?.let(::dateRangeRecord),
            builtOn = intent.builtOn?.toString(),
        )

    /**
     * This record with the goal [update] moves, its goal before the layoff the goal before the stretches it moved for
     * (SPEC AC 215, 148); without one, the goal it stores already.
     */
    fun PlanRecord.withGoal(update: GoalUpdate?): PlanRecord =
        if (update == null) this else copy(goalTimeSec = update.goalSec, goalBeforeLayoff = goalBeforeLayoffRecord(update.from))

    /**
     * The intent [record] stores (SPEC AC 185–187): every field as [planRecord] wrote it, its limited spans merged back
     * into maximal limited stretches, and those with a cap into maximal capped ones, and a Race plan's race week as its
     * method plans it for the race distance. A record from before intents were stored reads as a Race plan with down weeks
     * Off and nothing else.
     */
    fun planIntent(record: PlanRecord): PlanIntent {
        val (away, limited) = record.stretches.partition { Availabilities.parse(it.availability) == Availability.UNAVAILABLE }
        val dates = { r: StretchRecord -> stretch(r).dates }
        val raceDistanceM = record.raceDistanceMeters.takeIf { record.goalRaceDate != null }
        return PlanIntent(
            planType = PlanType.valueOf(record.planType),
            taperWeeks = record.taperWeeks,
            raceWeek = record.methodId?.let { id -> raceDistanceM?.let(methodFor(id)::raceWeek) },
            downWeekIndexes = record.downWeekIndexes.toSet(),
            replacedLongestRuns = record.replacedLongestRuns,
            replacedVolumes = record.replacedVolumes,
            awayStretches = away.map(::stretch),
            limitedStretches = stretchesOf(limited.flatMap(dates)),
            cappedStretches = stretchesOf(limited.filter { it.capSec != null }.flatMap(dates)),
            limitedWeekdays = record.limitedWeekdays.mapKeys { DayOfWeek.valueOf(it.key) },
            runCaps = record.runCaps?.mapKeys { LocalDate.parse(it.key) },
            levels = record.levels?.let { WeekLevels(it.beforeWeek1, it.weeks, it.leadIn, it.beforeLeadIn) },
            realignedLayoff = record.realignedLayoff?.let { DateStretch(LocalDate.parse(it.first), LocalDate.parse(it.last)) },
            builtOn = record.builtOn?.let(LocalDate::parse),
            recoveryFrom = record.raceDate?.takeIf { record.planType == PlanType.POST_RACE.name }?.let(LocalDate::parse),
        )
    }

    /**
     * The accepted deviations [record] stores (move SPEC AC 110), as the domain reads them; an entry whose dates do not
     * parse is left out rather than failing the record.
     */
    fun acceptedDeviations(record: PlanRecord): List<AcceptedDeviation> =
        record.acceptedDeviations.mapNotNull { r ->
            val date = runCatching { LocalDate.parse(r.date) }.getOrNull() ?: return@mapNotNull null
            val monday = r.weekMonday?.let { runCatching { LocalDate.parse(it) }.getOrNull() ?: return@mapNotNull null }
            val targets = r.targets.mapValues { (_, d) -> runCatching { LocalDate.parse(d) }.getOrNull() ?: return@mapNotNull null }
            AcceptedDeviation(r.workoutId, date, r.label, monday, r.reason, targets)
        }

    /** [deviation] as a record stores it. */
    fun acceptedDeviationRecord(deviation: AcceptedDeviation): AcceptedDeviationRecord =
        AcceptedDeviationRecord(
            deviation.workoutId,
            deviation.date.toString(),
            deviation.label,
            deviation.weekMonday?.toString(),
            deviation.reason,
            deviation.targets.mapValues { it.value.toString() },
        )

    /** [dates] as a record stores a realigned plan's layoff. */
    fun dateRangeRecord(dates: DateStretch): DateRangeRecord = DateRangeRecord(dates.first.toString(), dates.last.toString())

    /** [levels] as a record stores them. */
    fun weekLevelsRecord(levels: WeekLevels): WeekLevelsRecord =
        WeekLevelsRecord(levels.beforeWeek1, levels.weeks, levels.leadIn, levels.beforeLeadIn)

    /** [dates] as a record stores a stretch with its [availability] and, for a limited one, its cap in seconds. */
    internal fun stretchRecord(
        dates: DateStretch,
        availability: Availability,
        capSec: Int? = null,
    ): StretchRecord = StretchRecord(dates.first.toString(), dates.last.toString(), availability.name, capSec)

    /** The days a stored stretch [r] covers. */
    internal fun stretch(r: StretchRecord): DateStretch = DateStretch(LocalDate.parse(r.first), LocalDate.parse(r.last))

    /**
     * The athlete's away [periods] as AWAY spans, in stored order, each with a negative id, which no intervals.icu event
     * has, taken from the period's stable id ([AwayPeriodRecord.stableId]), so it stays put through edits and other
     * periods' adds and deletes; a period's max minutes become its cap.
     */
    fun awaySpans(periods: List<AwayPeriodRecord>): List<CalendarSpan> =
        periods.mapIndexed { i, period ->
            CalendarSpan(
                eventId = awaySpanId(period.stableId(i)),
                kind = SpanKind.AWAY,
                first = LocalDate.parse(period.first),
                last = LocalDate.parse(period.last),
                name = "",
                note = period.note,
                availability = Availabilities.parse(period.availability),
                capSec = period.maxMinutes?.let { it * SECONDS_PER_MINUTE },
            )
        }

    /** A negative span id for the away period whose stable id is [id]. */
    private fun awaySpanId(id: String): Long = -1 - (UUID.nameUUIDFromBytes(id.toByteArray()).mostSignificantBits and Long.MAX_VALUE)

    private fun node(
        step: StepDto,
        singlePaces: Boolean,
    ): StepNode =
        if (step.reps != null) RepeatBlock(step.reps, step.steps.orEmpty().map { leaf(it, singlePaces) }) else leaf(step, singlePaces)

    /**
     * A read-back step in the unit its DTO states: a distance alone is a distance step, a duration alone a time step.
     * A paced step comes back with both and nothing saying which was written, so it keeps both amounts and no unit. With
     * [singlePaces], a pace target of one value is read as [pace] reads it and kept as [LeafStep.statedPace].
     */
    private fun leaf(
        step: StepDto,
        singlePaces: Boolean,
    ): LeafStep {
        val pace = pace(step, singlePaces)
        val target = step.pace
        val set = target != null && (target.start != null || target.end != null || (singlePaces && target.value != null))
        return LeafStep(
            label = step.text,
            durationSec = step.duration?.roundToInt(),
            distanceM = step.distance,
            distanceUnit = step.distance?.takeIf { step.duration == null }?.let(::distanceUnit),
            pace = pace,
            intensity = StepIntensity.entries.firstOrNull { it.wire == step.intensity } ?: StepIntensity.ACTIVE,
            unreadPaceUnits = target?.takeIf { pace == null && set }?.let { it.units ?: "(none)" },
            statedPace = singleValue(target).takeIf { singlePaces && pace != null },
        )
    }

    private fun distanceUnit(distanceM: Double): DistanceUnit {
        val offGrid = abs(distanceM - (distanceM / KM_GRID_M).roundToInt() * KM_GRID_M)
        return if (offGrid <= KM_GRID_TOLERANCE_M) DistanceUnit.KM else DistanceUnit.MI
    }

    /**
     * [step]'s pace target in sec/mi: its range, or, with [singlePaces], a single [PaceTargetDto.value] as a band
     * [SINGLE_PACE_SPREAD] either side of it; null without one, or in units that name no distance.
     */
    private fun pace(
        step: StepDto,
        singlePaces: Boolean,
    ): PaceBand? {
        val target = step.pace ?: return null
        val perMile = target.units?.let(::secondsPerMileFactor) ?: return null
        val bounds = listOfNotNull(target.start, target.end).map { it * perMile }
        val single = singleValue(target)?.takeIf { singlePaces }
        return when {
            bounds.isNotEmpty() -> PaceBand(bounds.min(), bounds.max())
            single != null -> PaceBand(single * (1 - SINGLE_PACE_SPREAD), single * (1 + SINGLE_PACE_SPREAD))
            else -> null
        }
    }

    /** [target]'s one pace in sec/mi when it is given as a single value with no range; else null. */
    private fun singleValue(target: PaceTargetDto?): Double? {
        if (target == null || target.start != null || target.end != null) return null
        val perMile = target.units?.let(::secondsPerMileFactor) ?: return null
        return target.value?.let { it * perMile }
    }

    /** How far either side of a single pace target its band reaches: as the race-pace band, 1%. App default (no book source). */
    const val SINGLE_PACE_SPREAD = 0.01

    /**
     * What a pace in [units] is multiplied by to give seconds per mile: `secs/km` × 1.609, `secs/500m` × 3.219; null for
     * units that name no distance this reads (a percentage of threshold, say), whose target is then reported unread.
     */
    fun secondsPerMileFactor(units: String): Double? {
        val match = PACE_UNITS.matchEntire(units.trim()) ?: return null
        val count = match.groupValues[1].ifEmpty { "1" }.toDouble()
        val metres = count * (PACE_UNIT_METRES[match.groupValues[2].lowercase()] ?: return null)
        return if (metres > 0) METERS_PER_MILE / metres else null
    }

    private fun date(text: String): LocalDate = LocalDate.parse(text.take(DATE_LENGTH))
}
