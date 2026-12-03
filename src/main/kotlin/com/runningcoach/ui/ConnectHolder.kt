package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.prefsIo
import com.runningcoach.data.API_KEY_ACCOUNT
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteDto
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.SecretStoreException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The connect form and, once connected, the live [session]; `toString()` never reveals [apiKeyInput]. [starting] is
 * true until [ConnectHolder.restore] has decided whether a stored connection exists, so the form never flashes on a
 * launch that reconnects. [loggingOut] is true from the moment a logout starts until it ends. [athleteNames] maps
 * athlete ids to their intervals.icu names. [addAthleteInput], [athleteError] and [athleteBusy] belong to adding and
 * removing coached athletes, which only Settings does: the connect form never edits the coached list. [lookupName] is
 * the name the add-athlete lookup found for the id typed now, and [lookupError] why it found none. [replacingKey] and
 * [keyError] belong to replacing the API key, which the state never holds.
 */
data class ConnectState(
    val apiKeyInput: String = "",
    val ownIdInput: String = "",
    val saving: Boolean = false,
    val error: String? = null,
    val session: AthleteSession? = null,
    val starting: Boolean = false,
    val loggingOut: Boolean = false,
    val athleteNames: Map<String, String> = emptyMap(),
    val addAthleteInput: String = "",
    val athleteBusy: Boolean = false,
    val athleteError: String? = null,
    val lookupName: String? = null,
    val lookupError: String? = null,
    val replacingKey: Boolean = false,
    val keyError: String? = null,
) {
    /** [id]'s intervals.icu name, or the id itself while no name is known. */
    fun nameOf(id: String): String = athleteNames[id] ?: id

    override fun toString(): String =
        "ConnectState(apiKeyInput=***, ownIdInput=$ownIdInput, saving=$saving, error=$error, session=$session, " +
            "starting=$starting, loggingOut=$loggingOut, athleteNames=$athleteNames, addAthleteInput=$addAthleteInput, " +
            "athleteBusy=$athleteBusy, athleteError=$athleteError, lookupName=$lookupName, lookupError=$lookupError, " +
            "replacingKey=$replacingKey, keyError=$keyError)"
}

/**
 * Connects to intervals.icu: checks the own athlete id with a GET, then stores the API key in the OS secret store and
 * only the ids in the preferences file. Nothing is persisted unless the id checks out and the key is stored. The
 * coached athletes saved for that owner are kept as they are; Settings adds and removes them.
 *
 * Work that belongs to one session (name refreshes, athlete edits and the [sessionScope] the app shell's holders run
 * in) is cancelled, and waited for, before that session's client is closed, so no request ever runs on a closed
 * client; cancellation always propagates and is never reported as an error.
 */
class ConnectHolder(
    private val services: AppServices,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(ConnectState(starting = true))
    val state: StateFlow<ConnectState> = mutableState.asStateFlow()

    /** The current session and the job its work runs under; not a child of [scope], so it never holds that scope open. */
    @Volatile
    private var work: Pair<AthleteSession, CompletableJob>? = null

    /** The add-athlete lookup for the input as it stands; a newer input cancels it. */
    private var lookup: Job? = null

    /** Where the API key is kept, as Settings names it. */
    val keyLocation: String get() = services.secretStore.locationLabel

    fun onApiKey(v: String) = mutableState.update { it.copy(apiKeyInput = v) }

    fun onOwnId(v: String) = mutableState.update { it.copy(ownIdInput = v) }

    /**
     * Sets the add-athlete input and, once it reads as an athlete id (`i` and digits) and has rested for
     * [ATHLETE_LOOKUP_DELAY_MS], looks the athlete up with `GET /athlete/{id}` (SPEC AC 123). Each input cancels the
     * lookup before it, so a result for an input since changed is never shown.
     */
    fun onAddAthleteInput(v: String) {
        lookup?.cancel()
        mutableState.update { it.copy(addAthleteInput = v, lookupName = null, lookupError = null) }
        val session = state.value.session ?: return
        val id = v.trim()
        if (!ATHLETE_ID.matches(id)) return
        lookup =
            sessionScope(session).launch {
                delay(ATHLETE_LOOKUP_DELAY_MS)
                val (name, error) =
                    try {
                        (session.client.getAthlete(id).displayName() ?: id) to null
                    } catch (e: IntervalsApiException) {
                        null to athleteCheckError(id, e)
                    }
                mutableState.update { it.copy(lookupName = name, lookupError = error) }
            }
    }

    /**
     * The scope for [session]'s work; logging out cancels it and waits for it before closing the client. Already
     * cancelled when [session] is not the current session.
     */
    fun sessionScope(session: AthleteSession): CoroutineScope {
        val job = work?.takeIf { it.first === session }?.second ?: Job().apply { cancel() }
        return CoroutineScope(scope.coroutineContext.minusKey(Job) + job)
    }

    /**
     * Validates the form, checks the own id with `GET /athlete/{id}` (AC 72), stores the key (AC 70, 75) and the ids
     * (AC 73), then replaces any previous session. Sends no request when the id is invalid (AC 74), and does nothing
     * while a connect is already running.
     */
    fun save(): Job {
        val form = state.value
        val key = form.apiKeyInput.trim()
        val ownId = form.ownIdInput.trim()
        val inputError =
            when {
                key.isEmpty() -> "API key must not be empty"
                !isValidId(ownId) -> "Own athlete id must not be empty, \".\", \"..\" or only dots"
                else -> null
            }
        if (inputError != null) {
            mutableState.update { if (it.saving) it else it.copy(error = inputError, starting = false) }
            return completedJob()
        }
        if (!claim({ it.saving }) { it.copy(saving = true, error = null, starting = false) }) return completedJob()
        return scope.launch {
            try {
                val error = connect(key, ownId)
                mutableState.update { it.copy(error = error) }
            } finally {
                mutableState.update { it.copy(saving = false) }
            }
        }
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
                services.prefsIo("read") { it.load() }
            } catch (e: PreferencesException) {
                return fail(e.message)
            }
        val ownId = prefs.ownerAthleteId ?: return
        mutableState.update { it.copy(ownIdInput = ownId, athleteNames = prefs.athleteNames) }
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
     * failed read keeps the cached name; nothing here changes the connection. Runs in the session's scope, and never
     * writes once that session is logging out or its owner is no longer the saved one.
     */
    fun refreshNames(): Job {
        val session = state.value.session ?: return completedJob()
        return sessionScope(session).launch {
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
            if (names.isEmpty() || !isCurrent(session)) return@launch
            mutableState.update { it.copy(athleteNames = it.athleteNames + names) }
            savePrefsQuietly { if (it.ownerAthleteId == session.ownerId) it.copy(athleteNames = it.athleteNames + names) else it }
        }
    }

    /**
     * Adds the coached athlete typed in [ConnectState.addAthleteInput] after `GET /athlete/{id}` confirms the key can
     * read them; persists the id and name, lists them in the session and clears the input. Nothing changes when the id
     * is invalid, already listed or refused, or while another athlete edit or a logout is running. The add checks the
     * athlete itself, so a pending lookup of the input is dropped.
     */
    fun addCoached(): Job {
        lookup?.cancel()
        val current = state.value
        val session = current.session ?: return completedJob()
        val id = current.addAthleteInput.trim()
        val inputError =
            when {
                !isValidId(id) -> "Athlete id must not be empty, \".\", \"..\" or only dots"
                id in session.athleteIds -> "${current.nameOf(id)} is already listed"
                else -> null
            }
        if (inputError != null) {
            mutableState.update { if (it.athleteBusy) it else it.copy(athleteError = inputError) }
            return completedJob()
        }
        if (!claimAthleteEdit()) return completedJob()
        return sessionScope(session).launch {
            try {
                val name =
                    try {
                        session.client.getAthlete(id).displayName()
                    } catch (e: IntervalsApiException) {
                        mutableState.update { it.copy(athleteError = athleteCheckError(id, e)) }
                        return@launch
                    }
                if (!isCurrent(session)) return@launch
                val coached = session.athleteIds.drop(1) + id
                val named = name?.let { mapOf(id to it) }.orEmpty()
                val error =
                    savePrefs {
                        if (it.ownerAthleteId !=
                            session.ownerId
                        ) {
                            it
                        } else {
                            it.copy(coachedAthleteIds = coached, athleteNames = it.athleteNames + named)
                        }
                    }
                if (error != null) {
                    mutableState.update { it.copy(athleteError = error) }
                    return@launch
                }
                session.setCoached(coached)
                mutableState.update {
                    it.copy(
                        athleteNames = it.athleteNames + named,
                        addAthleteInput = if (it.addAthleteInput.trim() == id) "" else it.addAthleteInput,
                        lookupName = if (it.addAthleteInput.trim() == id) null else it.lookupName,
                    )
                }
            } finally {
                mutableState.update { it.copy(athleteBusy = false) }
            }
        }
    }

    /** Why `GET /athlete/[id]` failed with [e], as the add-athlete form says it. */
    private fun athleteCheckError(
        id: String,
        e: IntervalsApiException,
    ): String =
        if (e.status in REJECTED_STATUSES) {
            "intervals.icu refused athlete id $id (HTTP ${e.status}). Check the id, or that this key can read that athlete."
        } else {
            "Could not check athlete $id: ${e.message}"
        }

    /**
     * Replaces the API key with [newKey] (SPEC AC 121): checks it with `GET /athlete/{ownerId}`, and only once that
     * succeeds stores it in the OS secret store and reconnects with it. A refused or failed check keeps the current key
     * and session and sets [ConnectState.keyError]. Refused while a plan write runs, like a logout; does nothing while
     * a replace or a logout is already running.
     */
    fun replaceKey(newKey: String): Job {
        val session = state.value.session ?: return completedJob()
        val key = newKey.trim()
        if (key.isEmpty()) {
            mutableState.update { it.copy(keyError = "API key must not be empty") }
            return completedJob()
        }
        if (!claim({ it.replacingKey || it.loggingOut }) { it.copy(replacingKey = true, keyError = null) }) return completedJob()
        return scope.launch {
            try {
                val error = replace(session, key)
                mutableState.update { it.copy(keyError = error) }
            } finally {
                mutableState.update { it.copy(replacingKey = false) }
            }
        }
    }

    /** Checks [key] for [session]'s owner, then stores it and reconnects; returns the user-facing error, or null once done. */
    private suspend fun replace(
        session: AthleteSession,
        key: String,
    ): String? {
        val client = services.clientFor(key)
        var handedOff = false
        try {
            try {
                client.getAthlete(session.ownerId)
            } catch (e: IntervalsApiException) {
                val why = if (e.status in REJECTED_STATUSES) "intervals.icu refused this key (HTTP ${e.status})" else "${e.message}"
                return "Could not check the new key: $why. The current key is kept."
            }
            if (!isCurrent(session)) return null
            // The session ends with its key, so a write must never be running on it.
            if (!session.writes.close()) return WRITE_RUNNING_KEY_MESSAGE
            try {
                io { services.secretStore.write(API_KEY_ACCOUNT, key) }
            } catch (e: SecretStoreException) {
                session.writes.reopen()
                return "Could not save the API key to the secret store: ${e.message}"
            }
            replaceSession(AthleteSession(client, session.ownerId, session.athleteIds, services))
            handedOff = true
            return null
        } finally {
            if (!handedOff) client.close()
        }
    }

    /**
     * Stops coaching [id]: removes them from the preferences and the session; their per-athlete settings are kept. The
     * owner is never removed, nor an athlete whose plan write is still running.
     */
    fun removeCoached(id: String): Job {
        val session = state.value.session ?: return completedJob()
        if (id == session.ownerId || id !in session.athleteIds) return completedJob()
        if (id in session.writes.inFlight.value) {
            mutableState.update {
                it.copy(athleteError = "A plan write for ${it.nameOf(id)} is still running; remove them once it finishes.")
            }
            return completedJob()
        }
        if (!claimAthleteEdit()) return completedJob()
        return sessionScope(session).launch {
            try {
                val coached = session.athleteIds.drop(1) - id
                val error = savePrefs { if (it.ownerAthleteId == session.ownerId) it.copy(coachedAthleteIds = coached) else it }
                if (error == null && isCurrent(session)) session.setCoached(coached)
                mutableState.update { it.copy(athleteError = error) }
            } finally {
                mutableState.update { it.copy(athleteBusy = false) }
            }
        }
    }

    /**
     * Logs out: deletes the API key from the OS secret store, stops the session's work and closes its client. With
     * [clearLocalData] the preferences file is reset too, keeping only display settings; otherwise the athletes and
     * settings stay for the next connect. Refused while a plan write is running, so a write is never cut off halfway,
     * and while the key is being replaced; a failed key deletion keeps the session and reports the error.
     */
    fun logout(clearLocalData: Boolean): Job {
        val current = state.value
        val session = current.session ?: return completedJob()
        if (current.loggingOut || current.replacingKey) return completedJob()
        // Closing the write gate refuses any later write, so none can start while the logout runs.
        if (!session.writes.close()) {
            mutableState.update { it.copy(error = WRITE_RUNNING_MESSAGE) }
            return completedJob()
        }
        // Marked before the first suspension, so late name refreshes and athlete edits see the session ending.
        mutableState.update { it.copy(loggingOut = true, error = null) }
        return scope.launch {
            try {
                io { services.secretStore.delete(API_KEY_ACCOUNT) }
            } catch (e: SecretStoreException) {
                session.writes.reopen()
                mutableState.update {
                    it.copy(loggingOut = false, error = "Could not remove the API key from the secret store: ${e.message}")
                }
                return@launch
            }
            endWork(session)
            val prefsError = if (clearLocalData) savePrefs { AppPreferences(display = it.display) } else null
            session.close()
            mutableState.value =
                if (clearLocalData) {
                    ConnectState(error = prefsError)
                } else {
                    ConnectState(ownIdInput = session.ownerId, athleteNames = state.value.athleteNames)
                }
        }
    }

    /** Checks, persists and opens the connection; returns the user-facing error, or null once connected. */
    private suspend fun connect(
        key: String,
        ownId: String,
    ): String? {
        val client = services.clientFor(key)
        var handedOff = false
        try {
            val name =
                try {
                    client.getAthlete(ownId).displayName()
                } catch (e: IntervalsApiException) {
                    return if (e.status in REJECTED_STATUSES) {
                        "intervals.icu refused these athlete ids: $ownId (HTTP ${e.status})"
                    } else {
                        "Could not check athlete $ownId: ${e.message}"
                    }
                }
            val names = name?.let { mapOf(ownId to it) }.orEmpty()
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
            val saved = persistIds(ownId, names, previousKey).getOrElse { return it.message }
            mutableState.update { it.copy(athleteNames = it.athleteNames + names) }
            replaceSession(AthleteSession(client, ownId, AthleteSession.athleteIds(ownId, saved.coachedAthleteIds), services))
            handedOff = true
            return null
        } finally {
            if (!handedOff) client.close()
        }
    }

    /**
     * Saves [ownId] as the owner, keeping the coached athletes saved for that owner and dropping those saved for
     * another; on failure puts back [previousKey], or removes the just-stored key when there was none, so a failed
     * connect leaves the previous connection as it was.
     */
    private suspend fun persistIds(
        ownId: String,
        names: Map<String, String>,
        previousKey: String?,
    ): Result<AppPreferences> {
        val failure =
            try {
                return Result.success(
                    services.prefsIo("save") { store ->
                        store.update {
                            val coached = if (it.ownerAthleteId == ownId) it.coachedAthleteIds else emptyList()
                            it.copy(
                                ownerAthleteId = ownId,
                                coachedAthleteIds = AthleteSession.athleteIds(ownId, coached).drop(1),
                                athleteNames = it.athleteNames + names,
                            )
                        }
                    },
                )
            } catch (e: PreferencesException) {
                e
            }
        val message =
            try {
                io {
                    if (previousKey != null) {
                        services.secretStore.write(API_KEY_ACCOUNT, previousKey)
                    } else {
                        services.secretStore.delete(API_KEY_ACCOUNT)
                    }
                }
                failure.message
            } catch (e: SecretStoreException) {
                "${failure.message}; restoring the previous API key in the secret store also failed: ${e.message}"
            }
        return Result.failure(IllegalStateException(message, failure))
    }

    private suspend fun <T> io(block: () -> T): T = withContext(services.ioDispatcher) { block() }

    /** Updates the preferences file; returns the user-facing error, or null once saved. */
    private suspend fun savePrefs(transform: (AppPreferences) -> AppPreferences): String? =
        try {
            services.prefsIo("save") { it.update(transform) }
            null
        } catch (e: PreferencesException) {
            e.message
        }

    /** Updates a cache in the preferences file; a failure only loses the cache, so it is logged, not shown. */
    private suspend fun savePrefsQuietly(transform: (AppPreferences) -> AppPreferences) {
        savePrefs(transform)?.let(services.logger)
    }

    private fun AthleteDto.displayName(): String? = name?.trim()?.takeIf { it.isNotEmpty() }

    /** Whether [session] is still the live session and not logging out. */
    private fun isCurrent(session: AthleteSession): Boolean = state.value.let { it.session === session && !it.loggingOut }

    /** Opens [session], then stops the previous session's work and closes its client. */
    private suspend fun replaceSession(session: AthleteSession) {
        val previous = state.value.session
        work = session to SupervisorJob()
        mutableState.update { it.copy(session = session, apiKeyInput = "", error = null) }
        if (previous != null) {
            endWork(previous)
            previous.close()
        }
    }

    /** Cancels [session]'s work and waits until all of it has stopped. */
    private suspend fun endWork(session: AthleteSession) {
        val ending = work?.takeIf { it.first === session } ?: return
        work = null
        ending.second.cancelAndJoin()
    }

    /** Marks an athlete edit as running; false, changing nothing, while one already runs or the session is logging out. */
    private fun claimAthleteEdit(): Boolean =
        claim({ it.athleteBusy || it.loggingOut }) { it.copy(athleteBusy = true, athleteError = null) }

    /** Applies [mark] unless [busy] holds, atomically; true when it was applied. */
    private fun claim(
        busy: (ConnectState) -> Boolean,
        mark: (ConnectState) -> ConnectState,
    ): Boolean {
        while (true) {
            val current = mutableState.value
            if (busy(current)) return false
            if (mutableState.compareAndSet(current, mark(current))) return true
        }
    }

    private fun fail(message: String?) = mutableState.update { it.copy(error = message) }

    private fun isValidId(id: String): Boolean = id.isNotEmpty() && id.any { it != '.' }

    companion object {
        /** How long the add-athlete input rests before it is looked up, so typing an id looks it up once (SPEC AC 123). */
        const val ATHLETE_LOOKUP_DELAY_MS = 400L

        /** Statuses meaning the key may not read that athlete, or the athlete does not exist (AC 72). */
        private val REJECTED_STATUSES = setOf(401, 403, 404)

        private const val WRITE_RUNNING_MESSAGE = "A plan write is still running. Log out once it finishes."

        private const val WRITE_RUNNING_KEY_MESSAGE = "A plan write is still running. Replace the key once it finishes."

        /** What the add-athlete lookup takes for an athlete id. */
        private val ATHLETE_ID = Regex("i\\d+")
    }
}
