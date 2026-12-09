@file:UseSerializers(StoredPlanRecordSerializer::class)

package com.runningcoach.data

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.longOrNull

internal val PreferencesJson =
    Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

/** Everything the app persists locally; the API key is never part of it (it lives in the [SecretStore]). */
@Serializable
data class AppPreferences(
    val ownerAthleteId: String? = null,
    val coachedAthleteIds: List<String> = emptyList(),
    /** Keyed by athlete id. */
    val athletes: Map<String, AthleteSettings> = emptyMap(),
    /** Keyed by plan folder id; each read with [StoredPlanRecordSerializer] (this file's `UseSerializers`). */
    val plans: Map<String, PlanRecord> = emptyMap(),
    /** Athlete display names from `GET /athlete/{id}`, keyed by athlete id; a cache, refreshed on every connect. */
    val athleteNames: Map<String, String> = emptyMap(),
    val display: DisplayPrefs = DisplayPrefs(),
    val oauthSignIn: Boolean = false,
) {
    /** [athleteId]'s stored settings, the defaults when none are stored. */
    fun settings(athleteId: String): AthleteSettings = athletes[athleteId] ?: AthleteSettings()

    /**
     * These preferences with an [AwayPeriodRecord.id] on every away period: a period stored before ids were keeps the
     * one [AwayPeriodRecord.stableId] derives, so every load agrees until a write stores it.
     */
    fun withAwayPeriodIds(): AppPreferences =
        if (athletes.values.all { s -> s.awayPeriods.all { it.id != null } }) {
            this
        } else {
            copy(
                athletes =
                    athletes.mapValues { (_, s) ->
                        s.copy(awayPeriods = s.awayPeriods.mapIndexed { i, p -> p.copy(id = p.stableId(i)) })
                    },
            )
        }

    /** These preferences with [transform] applied to [athleteId]'s [settings]. */
    fun withAthlete(
        athleteId: String,
        transform: (AthleteSettings) -> AthleteSettings,
    ): AppPreferences = copy(athletes = athletes + (athleteId to transform(settings(athleteId))))
}

/**
 * How the app shows itself; [units] is `MILES` or `KILOMETRES`, null until chosen, when the owner's intervals.icu
 * preference applies; [theme] is `SYSTEM`, `LIGHT` or `DARK`.
 */
@Serializable
data class DisplayPrefs(
    val units: String? = null,
    val theme: String = "SYSTEM",
)

/** Per-athlete settings and history kept by the app. */
@Serializable
data class AthleteSettings(
    val volumeCeilingMeters: Double? = null,
    val volumeCeilingSeconds: Double? = null,
    val hardEffortActivityIds: Set<String> = emptySet(),
    val manualRaceResults: List<ManualRaceRecord> = emptyList(),
    val injuryReports: List<InjuryReportRecord> = emptyList(),
    val rejectedFingerprints: Set<String> = emptySet(),
    val awayPeriods: List<AwayPeriodRecord> = emptyList(),
    val raceDistanceChoice: RaceDistanceChoiceRecord? = null,
)

/**
 * The race distance the user last picked in the plan builder, in metres, with the id of the upcoming calendar race at
 * that moment, null when there was none (SPEC AC 162): a different calendar race suggests its own distance again.
 */
@Serializable
data class RaceDistanceChoiceRecord(
    val distanceMeters: Double,
    val eventId: Long? = null,
)

/**
 * Days the athlete is away or limited, kept in the app only: [first] through [last] (`YYYY-MM-DD`), [availability]
 * `UNAVAILABLE`, `LIMITED` or `NORMAL`, [maxMinutes] a Limited day's cap, and an optional [note]. [id] stays the
 * period's through edits and other periods' deletes; the store gives one to every period it loads or saves, so it is
 * null only in a record not yet stored or stored before ids were.
 */
@Serializable
data class AwayPeriodRecord(
    val first: String,
    val last: String,
    val availability: String = "UNAVAILABLE",
    val maxMinutes: Int? = null,
    val note: String? = null,
    val id: String? = null,
) {
    /**
     * [id], or for a record without one, an id derived from its place [index] in the stored list and its fields: the
     * same on every load of an unchanged file, and stored by the next write ([AppPreferences.withAwayPeriodIds]).
     */
    fun stableId(index: Int): String = id ?: nameBasedUuid("away-period:$index:$first:$last:$availability:$maxMinutes:$note")

    companion object {
        /** A fresh id for a period being added. */
        fun newId(): String = newAwayPeriodId()
    }
}

/** A race result entered by hand; [date] is `YYYY-MM-DD`. */
@Serializable
data class ManualRaceRecord(
    val date: String,
    val distanceMeters: Double,
    val timeSeconds: Double,
)

/** An injury or illness reported in the app; dates are `YYYY-MM-DD`. */
@Serializable
data class InjuryReportRecord(
    val startDate: String,
    val note: String,
    val resolvedOn: String? = null,
)

/** Who built a plan folder: the values of [PlanRecord.origin]. */
object PlanOrigin {
    /** Built and written by RunningCoach's generator, so it is held to the app's rules. */
    const val GENERATED = "GENERATED"

    /** Built elsewhere (another tool or by hand); the app only recorded its method, so rule differences are informational. */
    const val EXTERNAL = "EXTERNAL"
}

/**
 * A plan folder's record: one the app created, or an external folder whose method the user chose; [method] is `DANIELS`
 * or `SINGLES`. [origin] ([PlanOrigin]) is always written, so the plan writer and the method choice each pass theirs;
 * a stored record from before it existed is read as [StoredPlanRecordSerializer] decides. [peakCeiling] is the ceiling a
 * generated plan was built under, in its method's unit, and [basis] the progression basis it was built from; each is
 * null for external plans and records written before it existed. [goalTimeSec] is the optional race goal in seconds,
 * also shared in folder details (never on an intervals.icu event); [goalBeforeLayoff] is set while it stands moved by a layoff card.
 *
 * A generated plan's intent (SPEC AC 185, `PlanIntent`): its [planType] (a `PlanType` name), a race plan's [taperWeeks]
 * before race week (null in a record from before they were stored, read as the 2 every race plan then had), its
 * down-week interval and down weeks (week indexes from the folder Monday), each down week's replaced longest run (and a
 * revised plan's, each week its Away card changed, the longest run it held before) and volume, its away stretches and limited
 * spans, its limited weekdays (`MONDAY`…`SUNDAY` to a cap in seconds, or null for none), each capped day's run cap in
 * its method's unit ([runCaps], `YYYY-MM-DD` keys; null in a record from before they were stored, whose capped days are
 * then judged by date alone), run days and long-run day, and
 * the [levels] it was built under. [raceDate] and [raceDistanceMeters] are a Race plan's goal race and a Post-race plan's
 * recovered race ([goalRaceDate] tells them apart), and [postRaceVolume] the latter's V_race. [revisedFrom] names the
 * folder a revised plan replaced, and [realignedLayoff] is a realigned plan's layoff. Every field defaults to what a record
 * from before it reads as: a Race plan with down weeks Off and nothing else (AC 187); [StoredPlanRecordSerializer] reads
 * the shapes earlier builds wrote. [movedEvents] maps each calendar event a move wrote whose plan link read back dropped,
 * or could not be read back, to the plan workout it holds and the athlete whose calendar holds it (event id to
 * [MovedEventRecord]; move SPEC AC 101, 105); [movedEventsOf] is the only way to read it for an athlete. [movedWorkouts]
 * maps each plan slot a move or swap wrote to its resulting date (`YYYY-MM-DD`, AC 109), and [acceptedDeviations] holds
 * the violations accepted for them (AC 110). [buildPeakWeek] is the athlete's biggest week of the 52 completed weeks
 * before the plan was built, in its method's unit, 0.0 when there was none (`Analytics.peakWeek12`); a revised or
 * shifted plan keeps the larger of its replaced plan's and the one on the day it was revised. It is null in a record
 * from before it was stored, whose plan the too-hard check does not hold to a past-year peak. [builtOn] is the day
 * (`YYYY-MM-DD`) the plan was created, rebuilt by a Realign card or revised by an Away card, which a shifted plan keeps;
 * null in a record from before it was stored, whose plan returns from every layoff. [pacesEstimated] marks a plan
 * whose paces were estimated from the athlete's easy runs, with no race or hard effort to set them (QA-1).
 * [deletedWorkouts] maps each workout the calendar's "Delete workout" deleted, or is deleting, to its
 * [DeletedWorkoutRecord] (availability SPEC AC 106); every reader of the plan leaves out those whose event is known to
 * be gone ([recordedDeletions]), and a revised or shifted plan's record holds none.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class PlanRecord(
    val folderId: Long,
    val ownerId: String,
    val athleteId: String,
    val method: String,
    val raceDate: String? = null,
    val raceDistanceMeters: Double? = null,
    val requestedStartDate: String? = null,
    val runsPerWeek: Int? = null,
    val peakCeiling: Double? = null,
    val basis: ProgressionBasisRecord? = null,
    val goalTimeSec: Int? = null,
    val goalBeforeLayoff: GoalBeforeLayoffRecord? = null,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    val origin: String = PlanOrigin.GENERATED,
    val planType: String = RACE_PLAN_TYPE,
    val taperWeeks: Int? = null,
    val downWeekEvery: Int? = null,
    val downWeekIndexes: List<Int> = emptyList(),
    val replacedLongestRuns: Map<Int, Double> = emptyMap(),
    val replacedVolumes: Map<Int, Double> = emptyMap(),
    val stretches: List<StretchRecord> = emptyList(),
    val limitedWeekdays: Map<String, Int?> = emptyMap(),
    val runCaps: Map<String, Double>? = null,
    val runDays: List<String>? = null,
    val longRunDay: String? = null,
    val levels: WeekLevelsRecord? = null,
    val revisedFrom: Long? = null,
    val realignedLayoff: DateRangeRecord? = null,
    val postRaceVolume: Double? = null,
    val movedEvents: Map<Long, MovedEventRecord> = emptyMap(),
    val movedWorkouts: Map<Long, String> = emptyMap(),
    val acceptedDeviations: List<AcceptedDeviationRecord> = emptyList(),
    val buildPeakWeek: Double? = null,
    val builtOn: String? = null,
    val pacesEstimated: Boolean = false,
    /** The unit the plan is written in (QA-6): `KM`, or null for miles, as every plan written before units were stored is. */
    val distanceUnit: String? = null,
    /**
     * Whether the plan's volume counts its walks' distance (COR-1): `false` for a plan generated since QA-24, sized in
     * running distance; null in a record from before, whose runs were sized with their walk backs counted, as they are
     * read. A revised or shifted plan keeps its replaced plan's, as it keeps its workouts.
     */
    val walksCounted: Boolean? = null,
    val deletedWorkouts: Map<Long, DeletedWorkoutRecord> = emptyMap(),
    /** A plan-specific override, shared in folder details; null for the method's default. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val volumeCeilingMeters: Double? = null,
    /** A plan-specific override, shared in folder details; null for the method's default. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val volumeCeilingSeconds: Double? = null,
    /** Distinguishes an explicitly cleared plan override from an older plan with no shared setting. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val volumeCeilingMetersConfigured: Boolean = false,
    /** Distinguishes an explicitly cleared plan override from an older plan with no shared setting. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val volumeCeilingSecondsConfigured: Boolean = false,
    /** The fitness anchor whose VDOT supplied this plan's paces; null in older and external plans. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val fitnessAnchor: FitnessAnchorRecord? = null,
    /** Shared-field edits not yet confirmed in the folder; device-local and never copied into the shared block. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val sharedDetailsPending: Set<String> = emptySet(),
    /** Last shared goal and ceiling values seen on this device, for detecting remote and local edits. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val sharedDetailsBaseline: SharedPlanDetailsBaseline? = null,
    /** Set for one analysis when a legacy local record conflicts with shared details but has no comparison baseline. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val sharedDetailsNotice: Boolean = false,
    /** The first date this browser tracked this plan; earlier local change history is not known. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val browserHistoryStartedOn: String? = null,
) {
    /**
     * [athleteId]'s [movedEvents] among [eventIds], the ids of that athlete's own event read: event id to workout id. A
     * mapping made on another athlete's calendar, or of an id their read does not hold, is never theirs to match or remove.
     */
    fun movedEventsOf(
        athleteId: String,
        eventIds: Collection<Long>,
    ): Map<Long, Long> {
        val read = eventIds.toSet()
        return movedEvents.filter { (id, moved) -> moved.athleteId == athleteId && id in read }.mapValues { it.value.workoutId }
    }

    /**
     * The workouts of [deletedWorkouts] whose calendar event is known to be gone, which every reader of the plan leaves
     * out (AC 111–118). A [DeletionState.PENDING] one, its outcome not yet known, stays in the plan as the calendar
     * still shows it (COR-1), until a read settles it.
     */
    val recordedDeletions: Set<Long> get() = deletedWorkouts.filterValues { it.state != DeletionState.PENDING }.keys

    /** Whether the folder is verified as an external plan (rule differences INFO); any origin but [PlanOrigin.GENERATED] is. */
    val external: Boolean get() = origin != PlanOrigin.GENERATED

    /** The goal race's date: a Race plan's [raceDate]; null for any other plan, a Post-race plan's being the race behind it. */
    val goalRaceDate: String? get() = raceDate.takeIf { planType == RACE_PLAN_TYPE }

    companion object {
        /** `PlanType.RACE`'s name: the type of a record written before types were stored (AC 187). */
        const val RACE_PLAN_TYPE = "RACE"
    }
}

/** The selected plan-builder anchor and the VDOT used to generate its paces. */
@Serializable
data class FitnessAnchorRecord(
    val source: String,
    val date: String,
    val distanceMeters: Double,
    val timeSeconds: Double,
    val vdot: Double,
    val activityId: String? = null,
)

/** A moved calendar event of [PlanRecord.movedEvents]: the plan workout [workoutId] it holds, on athlete [athleteId]'s calendar. */
@Serializable
data class MovedEventRecord(
    val workoutId: Long,
    val athleteId: String,
)

/**
 * An accepted deviation of [PlanRecord.acceptedDeviations] (`AcceptedDeviation`): plan slot [workoutId] on [date], the
 * violation's [label], its rule-table week's Monday [weekMonday] (dates `YYYY-MM-DD`), the user's [reason], and the
 * workouts its rule targets, each workout id to its date ([targets]; none: the slot itself).
 */
@Serializable
data class AcceptedDeviationRecord(
    val workoutId: Long,
    val date: String,
    val label: String,
    val weekMonday: String? = null,
    val reason: String,
    val targets: Map<Long, String> = emptyMap(),
)

/**
 * How far a workout's deletion got, the values of [DeletedWorkoutRecord.state] (availability SPEC-5): stored [PENDING]
 * before its calendar event is deleted, [EVENT_REMOVED] once the event is gone (its folder workout may remain),
 * [COMPLETE] once both read back gone.
 */
object DeletionState {
    const val PENDING = "PENDING"
    const val EVENT_REMOVED = "EVENT_REMOVED"
    const val COMPLETE = "COMPLETE"

    /** Every state a stored deletion may hold. */
    val ALL = setOf(PENDING, EVENT_REMOVED, COMPLETE)
}

/**
 * A deleted workout of [PlanRecord.deletedWorkouts]: dated [date] (`YYYY-MM-DD`) on athlete [athleteId]'s calendar,
 * whose calendar event was [eventId], and how far its deletion got ([state]). A [DeletionState.PENDING] one holds the
 * deviations its confirmed check accepts ([accepted], AC 110), stored with the plan's once the event is gone, whichever
 * read finds that out (COR-3); a later state holds none.
 */
@Serializable
data class DeletedWorkoutRecord(
    val date: String,
    val athleteId: String,
    val eventId: Long,
    val state: String,
    val accepted: List<AcceptedDeviationRecord> = emptyList(),
)

/** The days [first] through [last] (`YYYY-MM-DD`), as `DateStretch` holds them. */
@Serializable
data class DateRangeRecord(
    val first: String,
    val last: String,
)

/** A generated plan's progression level before full week 1 and of each full week, in its method's unit (`WeekLevels`). */
@Serializable
data class WeekLevelsRecord(
    val beforeWeek1: Double,
    val weeks: List<Double>,
    val leadIn: Double? = null,
    val beforeLeadIn: Double? = null,
)

/**
 * A dated stretch of availability a generated plan was built around, away or limited: [first] through [last]
 * (`YYYY-MM-DD`), [availability] `UNAVAILABLE` or `LIMITED`, and a limited span's cap in seconds, null for none (SPEC
 * AC 185).
 */
@Serializable
data class StretchRecord(
    val first: String,
    val last: String,
    val availability: String,
    val capSec: Int? = null,
)

/**
 * The goal in seconds from before the layoff of [layoffStart] through [layoffLast] (`YYYY-MM-DD`) moved it
 * (`GoalBeforeLayoff`); a record without [layoffLast] stands for its first day only.
 */
@Serializable
data class GoalBeforeLayoffRecord(
    val layoffStart: String,
    val goalTimeSec: Int,
    val layoffLast: String? = null,
)

/** Last shared goal and ceiling values seen by this device; never copied to the plan folder. */
@Serializable
data class SharedPlanDetailsBaseline(
    val goalTimeSec: Int? = null,
    val goalBeforeLayoff: GoalBeforeLayoffRecord? = null,
    val volumeCeilingMeters: Double? = null,
    val volumeCeilingMetersConfigured: Boolean = false,
    val volumeCeilingSeconds: Double? = null,
    val volumeCeilingSecondsConfigured: Boolean = false,
) {
    companion object {
        fun from(record: PlanRecord) =
            SharedPlanDetailsBaseline(
                record.goalTimeSec,
                record.goalBeforeLayoff,
                record.volumeCeilingMeters,
                record.volumeCeilingMetersConfigured,
                record.volumeCeilingSeconds,
                record.volumeCeilingSecondsConfigured,
            )
    }
}

/**
 * The athlete volumes a generated plan was built from, in its method's unit, so rule 1 judges the plan by them rather
 * than by history read later (`ProgressionBasis`): [recentInjury] turned regain off; [currentVolumeEdited] marks a
 * current volume the user typed.
 */
@Serializable
data class ProgressionBasisRecord(
    val currentVolume: Double,
    val establishedVolume: Double? = null,
    val recentInjury: Boolean = false,
    val recentLongestRun: Double? = null,
    val currentVolumeEdited: Boolean = false,
)

/**
 * Reads a stored [PlanRecord] as today's shape, whichever build wrote it:
 * - one with no `origin` field (written before it existed) is [PlanOrigin.GENERATED] only when it has the
 *   `requestedStartDate` the plan writer has stored on every record it wrote; a record without one was stored by
 *   choosing an external folder's method, so it is [PlanOrigin.EXTERNAL];
 * - the flat fields of the builds that first stored intents move to their places: `awayStretches` to `stretches`,
 *   `levelBeforeWeek1` with `weekLevels` to `levels`, `realignedLayoffFirst` with `realignedLayoffLast` to
 *   `realignedLayoff`, and a Post-race plan's `postRaceDate` and `postRaceDistanceMeters` to `raceDate` and
 *   `raceDistanceMeters`. A field already in its place wins, and a pair missing a half is dropped, as it was read then;
 * - a `movedEvents` entry a development build stored as a bare workout id, with no athlete, is dropped: an event id
 *   that names no calendar is never matched or removed;
 * - a `movedWorkouts` entry that is not a workout id to a date text, or an `acceptedDeviations` entry missing a field
 *   it needs or whose `targets` are not workout ids to date texts, is dropped, so one bad entry never keeps the rest of
 *   the file from loading; so is a `deletedWorkouts` entry that is not a workout id to a deletion with every field of
 *   its type, a date that reads as one and a known state (availability SPEC AC 107, SEC-2), and a malformed deviation
 *   its `accepted` list holds.
 */
internal object StoredPlanRecordSerializer : JsonTransformingSerializer<PlanRecord>(PlanRecord.serializer()) {
    override fun transformDeserialize(element: JsonElement): JsonElement {
        if (element !is JsonObject) return element
        val fields = element.toMutableMap()
        if ("origin" !in fields) {
            val origin = if (fields["requestedStartDate"].isAbsent()) PlanOrigin.EXTERNAL else PlanOrigin.GENERATED
            fields["origin"] = JsonPrimitive(origin)
        }
        moved(fields, "awayStretches", "stretches")
        nested(fields, "levels", "levelBeforeWeek1" to "beforeWeek1", "weekLevels" to "weeks")
        nested(fields, "realignedLayoff", "realignedLayoffFirst" to "first", "realignedLayoffLast" to "last")
        moved(fields, "postRaceDate", "raceDate")
        moved(fields, "postRaceDistanceMeters", "raceDistanceMeters")
        (fields["movedEvents"] as? JsonObject)?.let { moved -> fields["movedEvents"] = JsonObject(moved.filterValues { it is JsonObject }) }
        (fields["movedWorkouts"] as? JsonObject)?.let { moved ->
            fields["movedWorkouts"] = JsonObject(moved.filter { (id, date) -> id.toLongOrNull() != null && date.isText() })
        }
        (fields["acceptedDeviations"] as? JsonArray)?.let { accepted ->
            fields["acceptedDeviations"] = JsonArray(accepted.filter(::isDeviation))
        }
        (fields["deletedWorkouts"] as? JsonObject)?.let { deleted ->
            fields["deletedWorkouts"] =
                JsonObject(
                    deleted
                        .filter { (id, entry) -> id.toLongOrNull() != null && isDeletion(entry) }
                        .mapValues { (_, entry) -> withValidAccepted(entry as JsonObject) },
                )
        }
        return JsonObject(fields)
    }

    /**
     * Whether [entry] holds every field a [DeletedWorkoutRecord] needs, each of its type, with a date that reads as one
     * (SEC-2), a known state, and no `accepted` but a list.
     */
    private fun isDeletion(entry: JsonElement): Boolean =
        entry is JsonObject &&
            listOf("date", "athleteId").all { entry[it].isText() } &&
            isValidStoredDate((entry["date"] as JsonPrimitive).content) &&
            (entry["eventId"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull != null &&
            (entry["state"] as? JsonPrimitive)?.takeIf { it.isString }?.content in DeletionState.ALL &&
            entry["accepted"].let { it.isAbsent() || it is JsonArray }

    /** [entry] with only the well-formed deviations of its `accepted` list, as a plan's own are read. */
    private fun withValidAccepted(entry: JsonObject): JsonObject {
        val accepted = entry["accepted"] as? JsonArray ?: return entry
        return JsonObject(entry + ("accepted" to JsonArray(accepted.filter(::isDeviation))))
    }

    /** Removes [legacy] from [fields], its value moving to [key] when that holds none. */
    private fun moved(
        fields: MutableMap<String, JsonElement>,
        legacy: String,
        key: String,
    ) {
        val value = fields.remove(legacy) ?: return
        if (fields[key].isAbsent()) fields[key] = value
    }

    /** Removes each legacy key of [names] from [fields], their values moving to an object at [key] when all hold one. */
    private fun nested(
        fields: MutableMap<String, JsonElement>,
        key: String,
        vararg names: Pair<String, String>,
    ) {
        val values = names.mapNotNull { (legacy, name) -> fields.remove(legacy)?.takeUnless { it is JsonNull }?.let { name to it } }
        if (fields[key].isAbsent() && values.size == names.size) fields[key] = JsonObject(values.toMap())
    }

    private fun JsonElement?.isAbsent(): Boolean = this == null || this is JsonNull

    private fun JsonElement?.isText(): Boolean = this is JsonPrimitive && isString

    /** Whether [entry] holds every field an [AcceptedDeviationRecord] needs, each of its type. */
    private fun isDeviation(entry: JsonElement): Boolean =
        entry is JsonObject &&
            (entry["workoutId"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull != null &&
            listOf("date", "label", "reason").all { entry[it].isText() } &&
            entry["weekMonday"].let { it.isAbsent() || it.isText() } &&
            entry["targets"].let { targets ->
                targets.isAbsent() ||
                    (targets is JsonObject && targets.all { (id, date) -> id.toLongOrNull() != null && date.isText() })
            }
}
