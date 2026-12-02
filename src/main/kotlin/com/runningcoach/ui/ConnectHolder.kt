package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.data.API_KEY_ACCOUNT
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteDto
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.SecretStoreException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import java.io.IOException

/**
 * The connect form and, once connected, the live [session]; `toString()` never reveals [apiKeyInput]. [starting] is
 * true until [ConnectHolder.restore] has decided whether a stored connection exists, so the form never flashes on a
 * launch that reconnects. [athleteNames] maps athlete ids to their intervals.icu names. [athleteError] and
 * [athleteBusy] belong to adding and removing coached athletes.
 */
data class ConnectState(
    val apiKeyInput: String = "",
    val ownIdInput: String = "",
    val coachedIdsInput: String = "",
    val saving: Boolean = false,
    val error: String? = null,
    val session: AthleteSession? = null,
    val starting: Boolean = false,
    val athleteNames: Map<String, String> = emptyMap(),
    val athleteBusy: Boolean = false,
    val athleteError: String? = null,
) {
    /** [id]'s intervals.icu name, or the id itself while no name is known. */
    fun nameOf(id: String): String = athleteNames[id] ?: id

    override fun toString(): String =
        "ConnectState(apiKeyInput=***, ownIdInput=$ownIdInput, coachedIdsInput=$coachedIdsInput, saving=$saving, " +
            "error=$error, session=$session, starting=$starting, athleteNames=$athleteNames, athleteBusy=$athleteBusy, " +
            "athleteError=$athleteError)"
}

/**
 * Connects to intervals.icu: checks every athlete id with a GET, then stores the API key in the OS secret store and
 * only the ids in the preferences file. Nothing is persisted unless every id checks out and the key is stored.
 */
class ConnectHolder(
    private val services: AppServices,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(ConnectState(starting = true))
    val state: StateFlow<ConnectState> = mutableState.asStateFlow()

    fun onApiKey(v: String) = mutableState.update { it.copy(apiKeyInput = v) }

    fun onOwnId(v: String) = mutableState.update { it.copy(ownIdInput = v) }

    fun onCoachedIds(v: String) = mutableState.update { it.copy(coachedIdsInput = v) }

    /**
     * Validates the form, checks each id with `GET /athlete/{id}` (AC 72), stores the key (AC 70, 75) and the ids
     * (AC 73), then replaces any previous session. Sends no request when an id is invalid (AC 74).
     */
    fun save(): Job =
        scope.launch {
            val form = state.value
            val key = form.apiKeyInput.trim()
            val ownId = form.ownIdInput.trim()
            val coachedTokens = form.coachedIdsInput.split(ID_SEPARATORS).filter { it.isNotEmpty() }
            val inputError =
                when {
                    key.isEmpty() -> "API key must not be empty"
                    !isValidId(ownId) -> "Own athlete id must not be empty, \".\", \"..\" or only dots"
                    !coachedTokens.all(::isValidId) -> "Coached athlete ids must not include \".\", \"..\" or only dots"
                    else -> null
                }
            if (inputError != null) {
                mutableState.update { it.copy(error = inputError, starting = false) }
                return@launch
            }
            mutableState.update { it.copy(saving = true, error = null, starting = false) }
            val error = connect(key, AthleteSession.athleteIds(ownId, coachedTokens))
            mutableState.update { it.copy(saving = false, error = error) }
        }

    /**
     * Reconnects with the saved ids and the key from the OS secret store; sends no request. [ConnectState.starting]
     * stays true until it has either connected or found nothing to reconnect with.
     */
    fun restore(): Job =
        scope.launch {
            try {
                restoreSaved()
            } finally {
                mutableState.update { it.copy(starting = false) }
            }
        }

    private suspend fun restoreSaved() {
        val prefs =
            try {
                io { services.prefs.load() }
            } catch (e: IOException) {
                return fail("Could not read the preferences file: ${e.message}")
            } catch (e: SerializationException) {
                return fail("Could not read the preferences file: ${e.message}")
            }
        val ownId = prefs.ownerAthleteId ?: return
        mutableState.update {
            it.copy(
                ownIdInput = ownId,
                coachedIdsInput = prefs.coachedAthleteIds.joinToString(", "),
                athleteNames = prefs.athleteNames,
            )
        }
        val key =
            try {
                io { services.secretStore.read(API_KEY_ACCOUNT) }
            } catch (e: SecretStoreException) {
                return fail("Could not read the API key from the secret store: ${e.message}")
            } ?: return
        replaceSession(
            AthleteSession(services.clientFor(key), ownId, AthleteSession.athleteIds(ownId, prefs.coachedAthleteIds), services),
        )
    }

    /**
     * Reads every connected athlete's name with `GET /athlete/{id}` and caches the names in the preferences file. A
     * failed read keeps the cached name; nothing here changes the connection.
     */
    fun refreshNames(): Job =
        scope.launch {
            val session = state.value.session ?: return@launch
            val names =
                session.athleteIds
                    .mapNotNull { id ->
                        try {
                            session.client
                                .getAthlete(id)
                                .displayName()
                                ?.let { id to it }
                        } catch (e: IntervalsApiException) {
                            null
                        }
                    }.toMap()
            if (names.isEmpty() || state.value.session !== session) return@launch
            mutableState.update { it.copy(athleteNames = it.athleteNames + names) }
            savePrefsQuietly { it.copy(athleteNames = it.athleteNames + names) }
        }

    /**
     * Adds coached athlete [rawId] after `GET /athlete/{id}` confirms the key can read them; persists the id and name,
     * then lists them in the session. Nothing changes when the id is invalid, already listed or refused.
     */
    fun addCoached(rawId: String): Job =
        scope.launch {
            val session = state.value.session ?: return@launch
            val id = rawId.trim()
            val inputError =
                when {
                    !isValidId(id) -> "Athlete id must not be empty, \".\", \"..\" or only dots"
                    id in session.athleteIds -> "${state.value.nameOf(id)} is already listed"
                    else -> null
                }
            if (inputError != null) {
                mutableState.update { it.copy(athleteError = inputError) }
                return@launch
            }
            mutableState.update { it.copy(athleteBusy = true, athleteError = null) }
            val name =
                try {
                    session.client.getAthlete(id).displayName()
                } catch (e: IntervalsApiException) {
                    val message =
                        if (e.status in REJECTED_STATUSES) {
                            "intervals.icu refused athlete id $id (HTTP ${e.status}). Check the id, or that this key can read that athlete."
                        } else {
                            "Could not check athlete $id: ${e.message}"
                        }
                    mutableState.update { it.copy(athleteBusy = false, athleteError = message) }
                    return@launch
                }
            val coached = session.athleteIds.drop(1) + id
            val saved =
                savePrefs {
                    it.copy(coachedAthleteIds = coached, athleteNames = name?.let { n -> it.athleteNames + (id to n) } ?: it.athleteNames)
                }
            if (saved != null) {
                mutableState.update { it.copy(athleteBusy = false, athleteError = saved) }
                return@launch
            }
            session.setCoached(coached)
            mutableState.update {
                it.copy(
                    athleteBusy = false,
                    athleteNames = name?.let { n -> it.athleteNames + (id to n) } ?: it.athleteNames,
                    coachedIdsInput = coached.joinToString(", "),
                )
            }
        }

    /** Stops coaching [id]: removes them from the preferences and the session; their per-athlete settings are kept. */
    fun removeCoached(id: String): Job =
        scope.launch {
            val session = state.value.session ?: return@launch
            if (id == session.ownerId || id !in session.athleteIds) return@launch
            val coached = session.athleteIds.drop(1) - id
            mutableState.update { it.copy(athleteBusy = true, athleteError = null) }
            val error = savePrefs { it.copy(coachedAthleteIds = coached) }
            if (error == null) session.setCoached(coached)
            mutableState.update { it.copy(athleteBusy = false, athleteError = error, coachedIdsInput = coached.joinToString(", ")) }
        }

    /**
     * Logs out: deletes the API key from the OS secret store and closes the session. With [clearLocalData] the
     * preferences file is reset too, keeping only display settings; otherwise the athletes and settings stay for the
     * next connect. A failed key deletion keeps the session and reports the error.
     */
    fun logout(clearLocalData: Boolean): Job =
        scope.launch {
            val session = state.value.session ?: return@launch
            try {
                io { services.secretStore.delete(API_KEY_ACCOUNT) }
            } catch (e: SecretStoreException) {
                mutableState.update { it.copy(error = "Could not remove the API key from the secret store: ${e.message}") }
                return@launch
            }
            val prefsError = if (clearLocalData) savePrefs { AppPreferences(display = it.display) } else null
            session.close()
            mutableState.value =
                if (clearLocalData) {
                    ConnectState(error = prefsError)
                } else {
                    ConnectState(ownIdInput = session.ownerId, athleteNames = state.value.athleteNames)
                }
        }

    /** Checks, persists and opens the connection; returns the user-facing error, or null once connected. */
    private suspend fun connect(
        key: String,
        athleteIds: List<String>,
    ): String? {
        val ownId = athleteIds.first()
        val client = services.clientFor(key)
        var handedOff = false
        try {
            val rejected = mutableListOf<String>()
            val unchecked = mutableListOf<String>()
            val names = mutableMapOf<String, String>()
            for (id in athleteIds) {
                try {
                    client.getAthlete(id).displayName()?.let { names[id] = it }
                } catch (e: IntervalsApiException) {
                    if (e.status in REJECTED_STATUSES) rejected += "$id (HTTP ${e.status})" else unchecked += "$id: ${e.message}"
                }
            }
            val idErrors =
                listOfNotNull(
                    rejected.takeIf { it.isNotEmpty() }?.let { "intervals.icu refused these athlete ids: ${it.joinToString(", ")}" },
                    unchecked.takeIf { it.isNotEmpty() }?.let { "Could not check athlete ${it.joinToString("; ")}" },
                )
            if (idErrors.isNotEmpty()) return idErrors.joinToString("; ")
            // An unreadable previous key is treated as absent: a failed save then removes the key it wrote.
            val previousKey =
                try {
                    io { services.secretStore.read(API_KEY_ACCOUNT) }
                } catch (e: SecretStoreException) {
                    null
                }
            try {
                io { services.secretStore.write(API_KEY_ACCOUNT, key) }
            } catch (e: SecretStoreException) {
                return "Could not save the API key to the secret store: ${e.message}"
            }
            persistIds(ownId, athleteIds.drop(1), names, previousKey)?.let { return it }
            mutableState.update { it.copy(athleteNames = it.athleteNames + names) }
            replaceSession(AthleteSession(client, ownId, athleteIds, services))
            handedOff = true
            return null
        } finally {
            if (!handedOff) client.close()
        }
    }

    /**
     * Saves the ids; on failure puts back [previousKey], or removes the just-stored key when there was none, so a failed
     * connect leaves the previous connection as it was.
     */
    private suspend fun persistIds(
        ownId: String,
        coachedIds: List<String>,
        names: Map<String, String>,
        previousKey: String?,
    ): String? {
        val failure =
            try {
                io {
                    services.prefs.update {
                        it.copy(ownerAthleteId = ownId, coachedAthleteIds = coachedIds, athleteNames = it.athleteNames + names)
                    }
                }
                return null
            } catch (e: IOException) {
                e
            } catch (e: SerializationException) {
                e
            }
        val message = "Could not save the preferences file: ${failure.message}"
        return try {
            io {
                if (previousKey != null) {
                    services.secretStore.write(API_KEY_ACCOUNT, previousKey)
                } else {
                    services.secretStore.delete(API_KEY_ACCOUNT)
                }
            }
            message
        } catch (e: SecretStoreException) {
            "$message; restoring the previous API key in the secret store also failed: ${e.message}"
        }
    }

    private suspend fun <T> io(block: () -> T): T = withContext(services.ioDispatcher) { block() }

    /** Updates the preferences file; returns the user-facing error, or null once saved. */
    private suspend fun savePrefs(transform: (AppPreferences) -> AppPreferences): String? =
        try {
            io { services.prefs.update(transform) }
            null
        } catch (e: IOException) {
            "Could not save the preferences file: ${e.message}"
        } catch (e: SerializationException) {
            "Could not save the preferences file: ${e.message}"
        }

    /** Updates a cache in the preferences file; a failure only loses the cache, so it is logged, not shown. */
    private suspend fun savePrefsQuietly(transform: (AppPreferences) -> AppPreferences) {
        savePrefs(transform)?.let(services.logger)
    }

    private fun AthleteDto.displayName(): String? = name?.trim()?.takeIf { it.isNotEmpty() }

    private fun replaceSession(session: AthleteSession) {
        val previous = state.value.session
        mutableState.update { it.copy(session = session, apiKeyInput = "", error = null) }
        previous?.close()
    }

    private fun fail(message: String) = mutableState.update { it.copy(error = message) }

    private fun isValidId(id: String): Boolean = id.isNotEmpty() && id.any { it != '.' }

    private companion object {
        val ID_SEPARATORS = Regex("""[,\s]+""")

        /** Statuses meaning the key may not read that athlete, or the athlete does not exist (AC 72). */
        val REJECTED_STATUSES = setOf(401, 403, 404)
    }
}
