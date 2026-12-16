package com.runningcoach.app

import com.runningcoach.data.PreferencesAccess
import com.runningcoach.data.PreferencesAccessException
import kotlinx.serialization.SerializationException

/** The asynchronous, platform-backed preferences used by shared services. */
interface PreferencesServices {
    val preferences: PreferencesAccess
}

/** The preferences could not be read, written or parsed; [message] is shown to the user as it is. */
class PreferencesException(
    message: String,
    cause: Throwable,
    val missing: Boolean = false,
) : Exception(message, cause)

/** The failed call a write result names when preferences fail after a remote write. */
const val PREFERENCES_CALL = "preferences"

/** Runs an asynchronous preferences operation, preserving platform-specific failure reporting. */
suspend fun <T> PreferencesServices.preferencesIo(
    verb: String,
    block: suspend (PreferencesAccess) -> T,
): T =
    try {
        block(preferences)
    } catch (e: PreferencesAccessException) {
        throw PreferencesException(e.message ?: "Preferences are unavailable", e, e.missing)
    } catch (e: SerializationException) {
        throw PreferencesException("Could not $verb the preferences file: ${e.message}", e)
    } catch (e: Throwable) {
        throw platformPreferencesFailure(verb, e) ?: e
    }

internal expect fun platformPreferencesFailure(
    verb: String,
    error: Throwable,
): PreferencesException?
