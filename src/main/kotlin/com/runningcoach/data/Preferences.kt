@file:UseSerializers(StoredPlanRecordSerializer::class)

package com.runningcoach.data

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

private val PreferencesJson =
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
) {
    /** [athleteId]'s stored settings, the defaults when none are stored. */
    fun settings(athleteId: String): AthleteSettings = athletes[athleteId] ?: AthleteSettings()

    /** These preferences with [transform] applied to [athleteId]'s [settings]. */
    fun withAthlete(
        athleteId: String,
        transform: (AthleteSettings) -> AthleteSettings,
    ): AppPreferences = copy(athletes = athletes + (athleteId to transform(settings(athleteId))))
}

/** How the app shows itself; [units] is `MILES` or `KILOMETRES`, [theme] is `SYSTEM`, `LIGHT` or `DARK`. */
@Serializable
data class DisplayPrefs(
    val units: String = "MILES",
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
 * `UNAVAILABLE`, `LIMITED` or `NORMAL`, [maxMinutes] a Limited day's cap, and an optional [note].
 */
@Serializable
data class AwayPeriodRecord(
    val first: String,
    val last: String,
    val availability: String = "UNAVAILABLE",
    val maxMinutes: Int? = null,
    val note: String? = null,
)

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
 * kept here only (never on an intervals.icu event); [goalBeforeLayoff] is set while it stands moved by a layoff card.
 *
 * A generated plan's intent (SPEC AC 185, `PlanIntent`): its [planType] (`RACE`, `BASE`, `MAINTENANCE` or `POST_RACE`),
 * its down-week interval and down weeks (week indexes from the folder Monday), each down week's replaced longest run, its
 * away stretches and limited spans, its limited weekdays (`MONDAY`…`SUNDAY` to a cap in seconds, or null for none), run
 * days and long-run day, and the week levels it was built under. [revisedFrom] names the folder a revised plan replaced;
 * a realigned plan keeps its layoff's dates; a Post-race plan its race's date, distance and V_race. Every field defaults
 * to what a record from before it reads as: a Race plan with down weeks Off and nothing else (AC 187).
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
    val planType: String = "RACE",
    val downWeekEvery: Int? = null,
    val downWeekIndexes: List<Int> = emptyList(),
    val replacedLongestRuns: Map<Int, Double> = emptyMap(),
    val stretches: List<StretchRecord> = emptyList(),
    val limitedWeekdays: Map<String, Int?> = emptyMap(),
    val runDays: List<String>? = null,
    val longRunDay: String? = null,
    val weekLevels: List<Double>? = null,
    val levelBeforeWeek1: Double? = null,
    val revisedFrom: Long? = null,
    val realignedLayoffFirst: String? = null,
    val realignedLayoffLast: String? = null,
    val postRaceDate: String? = null,
    val postRaceDistanceMeters: Double? = null,
    val postRaceVolume: Double? = null,
) {
    /** Whether the folder is verified as an external plan (rule differences INFO); any origin but [PlanOrigin.GENERATED] is. */
    val external: Boolean get() = origin != PlanOrigin.GENERATED
}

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
 * Reads a stored [PlanRecord] with no `origin` field (written before it existed) as [PlanOrigin.GENERATED] only when it
 * has the `requestedStartDate` the plan writer has stored on every record it wrote; a record without one was stored by
 * choosing an external folder's method, so it is [PlanOrigin.EXTERNAL].
 */
internal object StoredPlanRecordSerializer : JsonTransformingSerializer<PlanRecord>(PlanRecord.serializer()) {
    override fun transformDeserialize(element: JsonElement): JsonElement {
        if (element !is JsonObject || "origin" in element) return element
        val start = element["requestedStartDate"]
        val origin = if (start == null || start is JsonNull) PlanOrigin.EXTERNAL else PlanOrigin.GENERATED
        return JsonObject(element + ("origin" to JsonPrimitive(origin)))
    }
}

/** Reads and writes [AppPreferences] as one JSON file; use a single store per file so its updates are serialised. */
class PreferencesStore(
    private val file: Path,
) {
    /** Returns the stored preferences, or defaults when the file does not exist yet. */
    fun load(): AppPreferences = if (Files.exists(file)) PreferencesJson.decodeFromString(Files.readString(file)) else AppPreferences()

    /** Writes [prefs] to a temp file beside the target and moves it into place, so a crash never leaves a partial file. */
    @Synchronized
    fun save(prefs: AppPreferences) {
        val dir = file.toAbsolutePath().parent
        Files.createDirectories(dir)
        val temp = Files.createTempFile(dir, file.fileName.toString(), ".tmp")
        try {
            Files.writeString(temp, PreferencesJson.encodeToString(prefs))
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /** Saves and returns [transform] applied to the stored preferences, atomically with respect to this store's other writes. */
    @Synchronized
    fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences = transform(load()).also(::save)

    /** Saves [transform] of [athleteId]'s stored settings, as [update] does, and returns the settings saved. */
    fun updateAthlete(
        athleteId: String,
        transform: (AthleteSettings) -> AthleteSettings,
    ): AthleteSettings = update { it.withAthlete(athleteId, transform) }.settings(athleteId)
}

/** The per-user OS application-data directory for this app. */
fun defaultAppDataDir(): Path = defaultAppDataDir(System.getProperty("os.name"), Path.of(System.getProperty("user.home")), System::getenv)

internal fun defaultAppDataDir(
    osName: String,
    home: Path,
    env: (String) -> String?,
): Path {
    val os = osName.lowercase()
    val base =
        when {
            os.startsWith("mac") -> home.resolve("Library").resolve("Application Support")
            os.startsWith("windows") -> absolutePath(env("APPDATA")) ?: home.resolve("AppData").resolve("Roaming")
            else -> absolutePath(env("XDG_CONFIG_HOME")) ?: home.resolve(".config")
        }
    return base.resolve(AppInfo.NAME)
}

/** An unset, empty, relative or invalid directory variable is ignored, as the XDG Base Directory spec requires. */
private fun absolutePath(value: String?): Path? =
    value
        ?.takeIf { it.isNotBlank() }
        ?.let { runCatching { Path.of(it) }.getOrNull() }
        ?.takeIf { it.isAbsolute }
