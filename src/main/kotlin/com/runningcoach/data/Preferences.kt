package com.runningcoach.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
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
    /** Keyed by plan folder id. */
    val plans: Map<String, PlanRecord> = emptyMap(),
    /** Athlete display names from `GET /athlete/{id}`, keyed by athlete id; a cache, refreshed on every connect. */
    val athleteNames: Map<String, String> = emptyMap(),
    val display: DisplayPrefs = DisplayPrefs(),
)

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

/** A plan folder created by the app; [method] is `DANIELS` or `SINGLES`. */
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
)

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
