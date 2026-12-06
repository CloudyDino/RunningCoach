package com.runningcoach.data

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Reads and writes [AppPreferences] as one JSON file; use a single store per file so its updates are serialised. */
class PreferencesStore(
    private val file: Path,
) {
    /** Returns the stored preferences, or defaults when the file does not exist yet. */
    fun load(): AppPreferences =
        if (Files.exists(
                file,
            )
        ) {
            PreferencesJson.decodeFromString<AppPreferences>(Files.readString(file)).withAwayPeriodIds()
        } else {
            AppPreferences()
        }

    /** Writes [prefs] to a temp file beside the target and moves it into place, so a crash never leaves a partial file. */
    @Synchronized
    fun save(prefs: AppPreferences) {
        val dir = file.toAbsolutePath().parent
        Files.createDirectories(dir)
        val temp = Files.createTempFile(dir, file.fileName.toString(), ".tmp")
        try {
            Files.writeString(temp, PreferencesJson.encodeToString(prefs.withAwayPeriodIds()))
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /** Saves and returns [transform] applied to the stored preferences, atomically with respect to this store's other writes. */
    @Synchronized
    fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences = transform(load()).withAwayPeriodIds().also(::save)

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
