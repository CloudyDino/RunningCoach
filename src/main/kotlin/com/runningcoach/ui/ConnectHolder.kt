package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.data.API_KEY_ACCOUNT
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

/** The connect form and, once connected, the live [session]; `toString()` never reveals [apiKeyInput]. */
data class ConnectState(
    val apiKeyInput: String = "",
    val ownIdInput: String = "",
    val coachedIdsInput: String = "",
    val saving: Boolean = false,
    val error: String? = null,
    val session: AthleteSession? = null,
) {
    override fun toString(): String =
        "ConnectState(apiKeyInput=***, ownIdInput=$ownIdInput, coachedIdsInput=$coachedIdsInput, saving=$saving, " +
            "error=$error, session=$session)"
}

/**
 * Connects to intervals.icu: checks every athlete id with a GET, then stores the API key in the OS secret store and
 * only the ids in the preferences file. Nothing is persisted unless every id checks out and the key is stored.
 */
class ConnectHolder(
    private val services: AppServices,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(ConnectState())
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
                mutableState.update { it.copy(error = inputError) }
                return@launch
            }
            mutableState.update { it.copy(saving = true, error = null) }
            val error = connect(key, AthleteSession.athleteIds(ownId, coachedTokens))
            mutableState.update { it.copy(saving = false, error = error) }
        }

    /** Reconnects with the saved ids and the key from the OS secret store; sends no request. */
    fun restore(): Job =
        scope.launch {
            val prefs =
                try {
                    io { services.prefs.load() }
                } catch (e: IOException) {
                    return@launch fail("Could not read the preferences file: ${e.message}")
                } catch (e: SerializationException) {
                    return@launch fail("Could not read the preferences file: ${e.message}")
                }
            val ownId = prefs.ownerAthleteId ?: return@launch
            mutableState.update { it.copy(ownIdInput = ownId, coachedIdsInput = prefs.coachedAthleteIds.joinToString(", ")) }
            val key =
                try {
                    io { services.secretStore.read(API_KEY_ACCOUNT) }
                } catch (e: SecretStoreException) {
                    return@launch fail("Could not read the API key from the secret store: ${e.message}")
                } ?: return@launch
            replaceSession(
                AthleteSession(services.clientFor(key), ownId, AthleteSession.athleteIds(ownId, prefs.coachedAthleteIds), services),
            )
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
            for (id in athleteIds) {
                try {
                    client.getAthlete(id)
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
            persistIds(ownId, athleteIds.drop(1), previousKey)?.let { return it }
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
        previousKey: String?,
    ): String? {
        val failure =
            try {
                io { services.prefs.update { it.copy(ownerAthleteId = ownId, coachedAthleteIds = coachedIds) } }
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
