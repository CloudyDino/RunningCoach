package com.runningcoach.app

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.SecretStore
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.time.Clock

/**
 * Everything the app reaches outside itself. Only `Main.kt` builds the production instance, so tests supply a
 * `MockEngine` factory, an in-memory secret store, a temp-dir [prefs] and a fixed [clock]. Use one instance per app,
 * so [prefs] stays the single store whose updates are serialised. Blocking secret-store and preferences I/O runs on
 * [ioDispatcher], never on the UI thread, except through [prefsBlocking]. [calendarWorkoutEdits] is whether this platform
 * moves and deletes calendar workouts that are not part of a plan. It is off unless a platform turns it on, so a new
 * one never sends a write it cannot recover: the desktop's `Main.kt` turns it on; the browser leaves it off until it can
 * recover an interrupted write (web SPEC "Calendar workouts").
 */
class AppServices(
    val engineFactory: () -> HttpClientEngine,
    val secretStore: SecretStore,
    val prefs: PreferencesStore,
    val clock: Clock,
    val delayMillis: suspend (Long) -> Unit,
    val logger: (String) -> Unit,
    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    val calendarWorkoutEdits: Boolean = false,
) {
    /** A new intervals.icu client on a fresh engine; the caller owns and closes it. */
    fun clientFor(
        apiKey: String,
        oauth: Boolean = false,
    ): IntervalsClient = IntervalsClient(engineFactory(), ApiCredentials(apiKey, oauth), IntervalsClient.BASE_URL, delayMillis, logger)
}

/** The preferences file could not be read, written or parsed; [message] is shown to the user as it is. */
class PreferencesException(
    message: String,
    cause: Throwable,
) : Exception(message, cause)

/** The failed call a write result names when the preferences file failed after a remote write. */
const val PREFERENCES_CALL = "preferences"

/**
 * Runs [block] on [AppServices.prefs] on the I/O dispatcher. Every caller handles the file failing the same way: an
 * I/O or format error becomes a [PreferencesException] reading "Could not [verb] the preferences file: <cause>".
 */
suspend fun <T> AppServices.prefsIo(
    verb: String,
    block: (PreferencesStore) -> T,
): T = withContext(ioDispatcher) { prefsBlocking(verb, block) }

/** [prefsIo] on the calling thread; it blocks on file I/O. */
fun <T> AppServices.prefsBlocking(
    verb: String,
    block: (PreferencesStore) -> T,
): T =
    try {
        block(prefs)
    } catch (e: IOException) {
        throw PreferencesException("Could not $verb the preferences file: ${e.message}", e)
    } catch (e: SerializationException) {
        throw PreferencesException("Could not $verb the preferences file: ${e.message}", e)
    }
