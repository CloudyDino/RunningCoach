package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.prefsIo
import com.runningcoach.data.API_KEY_ACCOUNT
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteDto
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.OAUTH_CLIENT_ID
import com.runningcoach.data.OAUTH_TOKEN_ACCOUNT
import com.runningcoach.data.OAuthAuthorization
import com.runningcoach.data.Secret
import com.runningcoach.data.SecretStoreException
import com.runningcoach.data.authorizeDesktopOAuth
import com.runningcoach.oauth.OAUTH_SCOPES
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * The connect form and, once connected, the live [session]; [apiKeyInput] is a [Secret], so `toString()` never reveals
 * it. [starting] is true until [ConnectHolder.restore] has decided whether a stored connection exists, so the form never
 * flashes on a launch that reconnects. [loggingOut] is true from the moment a logout starts until it ends.
 * [athleteNames] maps athlete ids to their intervals.icu names. [addAthleteInput], [athleteError] and [athleteBusy]
 * belong to adding and removing coached athletes, which only Settings does: the connect form never edits the coached
 * list. [lookupName] is the name the add-athlete lookup found for the id typed now, and [lookupError] why it found none.
 * [replacingKey], [keyError] and [keyReplaced] belong to replacing the API key. [oauth] records the credential type,
 * [oauthConnecting] tracks an in-progress sign-in, and [oauthRevoked] prevents a repeated revocation after deletion fails.
 */
data class ConnectState(
    val apiKeyInput: Secret = Secret(""),
    val ownIdInput: String = "",
    val saving: Boolean = false,
    val oauthConnecting: Boolean = false,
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
    val keyReplaced: Boolean = false,
    val oauth: Boolean = false,
    val oauthRevoked: Boolean = false,
    val oauthRevokeWarning: String? = null,
) {
    /** [id]'s intervals.icu name, or the id itself while no name is known. */
    fun nameOf(id: String): String = athleteNames[id] ?: id

    /** Whether the typed athlete id is one of [ids] already. */
    private fun inputListed(ids: List<String>): Boolean = addAthleteInput.trim() in ids

    /**
     * Whether "Add athlete" is enabled: the lookup found the typed athlete, who is not one of [ids] yet, and no athlete
     * edit or logout is running (SPEC AC 123).
     */
    fun canAddAthlete(ids: List<String>): Boolean = lookupName != null && !inputListed(ids) && !athleteBusy && !loggingOut

    /** What the lookup found for the typed id: "Found: {name}", and "· Already added" when it is one of [ids]; null before it finds anyone. */
    fun lookupLabel(ids: List<String>): String? = lookupName?.let { if (inputListed(ids)) "Found: $it · Already added" else "Found: $it" }

    /** Why "Log out" is disabled now, or null when it is enabled: a running plan write, or a key replace ([writing] is a write's flag). */
    fun logoutBlockedReason(writing: Boolean): String? =
        when {
            writing -> WRITE_RUNNING_LOGOUT_MESSAGE
            replacingKey -> REPLACING_KEY_LOGOUT_MESSAGE
            else -> null
        }
}

/** Why a logout is refused while a plan write runs. */
const val WRITE_RUNNING_LOGOUT_MESSAGE = "A plan write is still running. Log out once it finishes."

/** Why a logout is refused while the key is being replaced. */
const val REPLACING_KEY_LOGOUT_MESSAGE = "The API key is being replaced. Log out once it finishes."

/**
 * Connects to intervals.icu: checks the own athlete id with a GET, then stores the API key or token in the OS secret store and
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
    private val oauthClientId: String = OAUTH_CLIENT_ID,
    private val authorizeOAuth: suspend (String) -> OAuthAuthorization = ::authorizeDesktopOAuth,
) {
    private val mutableState = MutableStateFlow(ConnectState(starting = true))
    val state: StateFlow<ConnectState> = mutableState.asStateFlow()

    /** The current session and the job its work runs under; not a child of [scope], so it never holds that scope open. */
    @Volatile
    private var work: Pair<AthleteSession, CompletableJob>? = null

    /** The add-athlete lookup for the input as it stands; a newer input cancels it. */
    private var lookup: Job? = null
    private var oauthJob: Job? = null
    private val oauthLock = Any()

    /** Where the API key is kept, as Settings names it. */
    val keyLocation: String get() = services.secretStore.locationLabel

    fun onApiKey(v: String) = mutableState.update { it.copy(apiKeyInput = Secret(v)) }

    fun onOwnId(v: String) = mutableState.update { it.copy(ownIdInput = v) }

    fun dismissOAuthRevokeWarning() = mutableState.update { it.copy(oauthRevokeWarning = null) }

    fun signInOAuth(): Job {
        if (oauthClientId.isBlank()) {
            fail("OAuth is not configured in this build. Use an API key, or ask the app distributor to configure its public client id.")
            return completedJob()
        }
        if (!claim({ it.saving || it.oauthConnecting }) { it.copy(oauthConnecting = true, error = null, starting = false) }) {
            return completedJob()
        }
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                var claimedSaving = false
                var issuedToken: String? = null
                var connected = false
                try {
                    val authorization = authorizeOAuth(oauthClientId)
                    val token =
                        withContext(services.ioDispatcher) {
                            withTimeoutOrNull(30_000) {
                                services.clientFor("").use {
                                    it.exchangeOAuthCode(oauthClientId, authorization.code, authorization.verifier).also { response ->
                                        issuedToken = response.accessToken
                                    }
                                }
                            }
                        } ?: throw IllegalStateException("Sign-in timed out while exchanging the authorization code.")
                    val granted =
                        token.scope
                            .split(",")
                            .map { it.trim() }
                            .toSet()
                    require(
                        OAUTH_SCOPES.split(",").all { required ->
                            required in granted || required.endsWith(":READ") && required.replace(":READ", ":WRITE") in granted
                        },
                    ) {
                        "Not all required permissions were granted. Reconnect and allow every requested permission."
                    }
                    currentCoroutineContext().ensureActive()
                    val error =
                        connect(
                            token.accessToken,
                            token.athlete.id,
                            oauth = true,
                            checkError = { e ->
                                if (e.status in REJECTED_STATUSES) {
                                    "intervals.icu refused the signed-in account (HTTP ${e.status}). Try again, or use an API key."
                                } else {
                                    "Could not check the signed-in account: ${e.message}"
                                }
                            },
                            beforeOAuthPersistence = {
                                val context = currentCoroutineContext()
                                synchronized(oauthLock) {
                                    context.ensureActive()
                                    if (!claim({ it.saving }) { it.copy(saving = true, oauthConnecting = false) }) {
                                        throw kotlinx.coroutines.CancellationException("Another connection is starting.")
                                    }
                                    claimedSaving = true
                                }
                            },
                            onOAuthConnected = { connected = true },
                        )
                    mutableState.update { it.copy(error = error) }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: IntervalsApiException) {
                    fail(
                        if (e.path == "/oauth/token" && e.status != null) {
                            "Sign-in failed. Try again, or use an API key."
                        } else {
                            "Could not complete sign-in: ${e.message}"
                        },
                    )
                } catch (e: IOException) {
                    fail("Could not complete sign-in: ${e.message}")
                } catch (e: IllegalArgumentException) {
                    fail(e.message)
                } catch (e: IllegalStateException) {
                    fail(e.message)
                } finally {
                    val tokenToRevoke = issuedToken
                    if (tokenToRevoke != null && !connected) {
                        val revoked = withContext(NonCancellable) { services.clientFor(tokenToRevoke, true).use { revoke(it) } }
                        if (!revoked) {
                            mutableState.update {
                                it.copy(
                                    oauthRevokeWarning =
                                        "Sign-in stopped without revoking the access it granted. " +
                                            "Revoke RunningCoach in intervals.icu Settings → Apps.",
                                )
                            }
                        }
                    }
                    mutableState.update { it.copy(saving = if (claimedSaving) false else it.saving, oauthConnecting = false) }
                }
            }
        oauthJob = job
        job.start()
        return job
    }

    fun cancelOAuth() {
        synchronized(oauthLock) {
            if (state.value.oauthConnecting) oauthJob?.cancel()
        }
    }

    /**
     * Sets the add-athlete input and, once it reads as an athlete id (`i` and digits) and has rested for
     * [ATHLETE_LOOKUP_DELAY_MS], looks the athlete up with `GET /athlete/{id}` (SPEC AC 123). Each input cancels the
     * lookup before it, so a result for an input since changed is never shown. Returns the lookup's job, complete when
     * the input starts none.
     */
    fun onAddAthleteInput(v: String): Job {
        lookup?.cancel()
        mutableState.update { it.copy(addAthleteInput = v, lookupName = null, lookupError = null) }
        val session = state.value.session ?: return completedJob()
        val id = v.trim()
        if (!ATHLETE_ID.matches(id)) return completedJob()
        return sessionScope(session)
            .launch {
                delay(ATHLETE_LOOKUP_DELAY_MS)
                val (name, error) =
                    try {
                        (session.client.getAthlete(id).displayName() ?: id) to null
                    } catch (e: IntervalsApiException) {
                        null to athleteCheckError(id, e)
                    }
                if (isCurrent(session)) mutableState.update { it.copy(lookupName = name, lookupError = error) }
            }.also { lookup = it }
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
        val key = form.apiKeyInput.value.trim()
        val ownId = form.ownIdInput.trim()
        val inputError =
            when {
                key.isEmpty() -> EMPTY_KEY_MESSAGE
                !isValidId(ownId) -> "Own athlete id must not be empty, \".\", \"..\" or only dots"
                else -> null
            }
        if (inputError != null) {
            mutableState.update { if (it.saving) it else it.copy(error = inputError, starting = false) }
            return completedJob()
        }
        if (!claim({ it.saving }) { it.copy(saving = true, error = null, starting = false) }) return completedJob()
        val waiting = oauthJob?.takeIf { state.value.oauthConnecting }
        waiting?.cancel()
        return scope.launch {
            try {
                waiting?.join()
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
        val oauth = prefs.oauthSignIn
        val key =
            try {
                io { services.secretStore.read(if (oauth) OAUTH_TOKEN_ACCOUNT else API_KEY_ACCOUNT) }
            } catch (e: SecretStoreException) {
                val credential = if (oauth) "OAuth token" else "API key"
                return fail("Could not read the $credential from the secret store: ${e.message}")
            } ?: return
        replaceSession(
            AthleteSession(services.clientFor(key, oauth), ownId, AthleteSession.athleteIds(ownId, prefs.coachedAthleteIds), services) {
                state.value.nameOf(it)
            },
            oauth,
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
     * Adds the coached athlete typed in [ConnectState.addAthleteInput] once `GET /athlete/{id}` confirms the key can
     * read them; persists the id and name, lists them in the session and clears the input. The lookup's answer is that
     * check when it has found the typed athlete; otherwise the pending lookup is dropped and the add checks the athlete
     * itself. Nothing changes when the id is not an athlete id, already listed or refused, or while another athlete
     * edit or a logout is running.
     */
    fun addCoached(): Job {
        lookup?.cancel()
        val current = state.value
        val session = current.session ?: return completedJob()
        val id = current.addAthleteInput.trim()
        val inputError =
            when {
                !ATHLETE_ID.matches(id) -> INVALID_ATHLETE_ID_MESSAGE
                id in session.athleteIds -> "${current.nameOf(id)} is already listed"
                else -> null
            }
        if (inputError != null) {
            mutableState.update { if (it.athleteBusy) it else it.copy(athleteError = inputError) }
            return completedJob()
        }
        // Any input change clears lookupName, so a found name is always the typed id's; the lookup shows the id itself
        // for an athlete without a name.
        val found = current.lookupName
        if (!claimAthleteEdit()) return completedJob()
        return sessionScope(session).launch {
            try {
                val name =
                    if (found != null) {
                        found.takeIf { it != id }
                    } else {
                        try {
                            session.client.getAthlete(id).displayName()
                        } catch (e: IntervalsApiException) {
                            mutableState.update { it.copy(athleteError = athleteCheckError(id, e)) }
                            return@launch
                        }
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
        if (e.status == 403 && state.value.oauth) {
            "intervals.icu refused athlete $id (HTTP 403). Ask them to allow their coach's apps to access their data in Settings → Apps."
        } else if (e.status == 401 && state.value.oauth) {
            "Your intervals.icu sign-in has expired or was revoked. Sign in again. Disconnect in Settings → Account first."
        } else if (e.status in REJECTED_STATUSES && state.value.oauth) {
            "intervals.icu refused athlete id $id (HTTP ${e.status}). Check the id, or that this sign-in can read that athlete."
        } else if (e.status in REJECTED_STATUSES) {
            "intervals.icu refused athlete id $id (HTTP ${e.status}). Check the id, or that this key can read that athlete."
        } else {
            "Could not check athlete $id: ${e.message}"
        }

    /**
     * Replaces the API key with [newKey] (SPEC AC 121): [connect]s again as the session's owner with it, so the key is
     * stored only once `GET /athlete/{ownerId}` succeeds with it. The selected athlete stays selected when the new key
     * can read them, and [ConnectState.keyReplaced] confirms the change. A refused or failed check keeps the current key
     * and session and sets [ConnectState.keyError]. Refused while a plan write runs, and no write can start until the
     * replace ends; does nothing while a replace or a logout is already running.
     */
    fun replaceKey(newKey: String): Job {
        val session = state.value.session ?: return completedJob()
        if (state.value.oauth) {
            mutableState.update { it.copy(keyError = "Disconnect OAuth before using an API key.") }
            return completedJob()
        }
        val key = newKey.trim()
        if (key.isEmpty()) {
            mutableState.update { it.copy(keyError = EMPTY_KEY_MESSAGE) }
            return completedJob()
        }
        if (!claim({ it.replacingKey || it.loggingOut }) { it.copy(replacingKey = true, keyError = null, keyReplaced = false) }) {
            return completedJob()
        }
        // The session ends with its key, so a write must never be running on it.
        if (!session.writes.close()) {
            mutableState.update { it.copy(replacingKey = false, keyError = WRITE_RUNNING_KEY_MESSAGE) }
            return completedJob()
        }
        return scope.launch {
            var replaced = false
            try {
                val error = connect(key, session.ownerId, keep = session.selectedAthleteId.value, checkError = ::newKeyCheckError)
                replaced = error == null
                mutableState.update {
                    it.copy(
                        keyError =
                            error?.let { e ->
                                "${e.trimEnd('.')}. The current key is kept."
                            },
                        keyReplaced = replaced,
                    )
                }
            } finally {
                if (!replaced) session.writes.reopen()
                mutableState.update { it.copy(replacingKey = false) }
            }
        }
    }

    /** Why `GET /athlete/{ownerId}` with a new key failed with [e], as the replace-key field says it. */
    private fun newKeyCheckError(e: IntervalsApiException): String =
        if (e.status in REJECTED_STATUSES) {
            "intervals.icu refused this key (HTTP ${e.status})"
        } else {
            "Could not check the new key: ${e.message}"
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
     * Logs out: attempts OAuth revocation when applicable, deletes the credential from the OS secret store, stops the
     * session's work and closes its client. With
     * [clearLocalData] the preferences file is reset too, keeping only display settings; otherwise the athletes and
     * settings stay for the next connect. Refused, with the reason in [ConnectState.error], while a plan write is
     * running, so a write is never cut off halfway, and while the key is being replaced (it is not queued); a failed key
     * credential deletion keeps the session and reports the error.
     */
    fun logout(clearLocalData: Boolean): Job {
        val current = state.value
        val session = current.session ?: return completedJob()
        if (current.loggingOut) return completedJob()
        if (current.replacingKey) {
            mutableState.update { it.copy(error = REPLACING_KEY_LOGOUT_MESSAGE) }
            return completedJob()
        }
        // Closing the write gate refuses any later write, so none can start while the logout runs.
        if (!session.writes.close()) {
            mutableState.update { it.copy(error = WRITE_RUNNING_LOGOUT_MESSAGE) }
            return completedJob()
        }
        // Marked before the first suspension, so late name refreshes and athlete edits see the session ending.
        mutableState.update { it.copy(loggingOut = true, error = null) }
        return scope.launch {
            var revokeFailed = false
            if (current.oauth && !current.oauthRevoked) {
                if (revoke(session.client)) {
                    mutableState.update { it.copy(oauthRevoked = true) }
                } else {
                    revokeFailed = true
                }
            }
            try {
                io { services.secretStore.delete(if (current.oauth) OAUTH_TOKEN_ACCOUNT else API_KEY_ACCOUNT) }
            } catch (e: SecretStoreException) {
                if (!current.oauth || revokeFailed) session.writes.reopen()
                mutableState.update {
                    val credential = if (current.oauth) "OAuth token" else "API key"
                    it.copy(loggingOut = false, error = "Could not remove the $credential from the secret store: ${e.message}. Try again.")
                }
                return@launch
            }
            endWork(session)
            val prefsError = if (clearLocalData) savePrefs { AppPreferences(display = it.display) } else null
            session.close()
            val warning =
                if (revokeFailed) {
                    "Token removed from this computer, but access could not be revoked. Revoke RunningCoach in intervals.icu Settings → Apps."
                } else {
                    null
                }
            val error = listOfNotNull(prefsError, warning).joinToString(" ").ifEmpty { null }
            mutableState.value =
                if (clearLocalData) {
                    ConnectState(error = error, oauthRevokeWarning = state.value.oauthRevokeWarning)
                } else {
                    ConnectState(
                        ownIdInput = session.ownerId,
                        athleteNames = state.value.athleteNames,
                        error = error,
                        oauthRevokeWarning = state.value.oauthRevokeWarning,
                    )
                }
        }
    }

    private suspend fun revoke(client: IntervalsClient): Boolean =
        try {
            withContext(services.ioDispatcher) {
                withTimeoutOrNull(3_000) {
                    client.revokeOAuth()
                    true
                } ?: false
            }
        } catch (e: IntervalsApiException) {
            services.logger("Could not revoke OAuth access: ${e.message}")
            false
        }

    /**
     * Checks [key] against [ownId], persists both and opens the connection, replacing any session; returns the
     * user-facing error, or null once connected. [checkError] words a failed check. The new session selects [keep] when
     * it lists them and [key] can read them, and the owner otherwise. Stops before writing [key] when the stored key
     * cannot be read, leaving the store as it is.
     */
    private suspend fun connect(
        key: String,
        ownId: String,
        keep: String? = null,
        checkError: (IntervalsApiException) -> String = { e -> ownIdCheckError(ownId, e) },
        oauth: Boolean = false,
        beforeOAuthPersistence: suspend () -> Unit = {},
        onOAuthConnected: () -> Unit = {},
    ): String? {
        val client = services.clientFor(key, oauth)
        val account = if (oauth) OAUTH_TOKEN_ACCOUNT else API_KEY_ACCOUNT
        var handedOff = false
        try {
            val name =
                try {
                    client.getAthlete(ownId).displayName()
                } catch (e: IntervalsApiException) {
                    return checkError(e)
                }
            val selected = keep?.takeIf { it != ownId && client.canRead(it) }
            val names = name?.let { mapOf(ownId to it) }.orEmpty()
            // The key a failed save puts back. One that cannot be read could be neither put back nor told from none,
            // so the new key is never written over it.
            val previousKey =
                try {
                    io { services.secretStore.read(account) }
                } catch (e: SecretStoreException) {
                    return if (oauth) {
                        "Could not read the OAuth token already in the secret store, so the new token was not saved: ${e.message}"
                    } else {
                        "$UNREADABLE_KEY_MESSAGE: ${e.message}"
                    }
                }
            if (oauth) {
                currentCoroutineContext().ensureActive()
                beforeOAuthPersistence()
            }
            val context = currentCoroutineContext()
            return withContext(if (oauth) NonCancellable else context) {
                if (oauth) context.ensureActive()
                try {
                    io { services.secretStore.write(account, key) }
                } catch (e: SecretStoreException) {
                    val credential = if (oauth) "OAuth token" else "API key"
                    return@withContext "Could not save the $credential to the secret store: ${e.message}"
                }
                val saved = persistIds(ownId, names, previousKey, account, oauth).getOrElse { return@withContext it.message }
                mutableState.update { it.copy(athleteNames = it.athleteNames + names) }
                val session =
                    AthleteSession(client, ownId, AthleteSession.athleteIds(ownId, saved.coachedAthleteIds), services) {
                        state.value.nameOf(it)
                    }
                selected?.takeIf { it in session.athleteIds }?.let(session::select)
                replaceSession(session, oauth)
                handedOff = true
                if (oauth) onOAuthConnected()
                null
            }
        } finally {
            if (!handedOff) client.close()
        }
    }

    /** Why `GET /athlete/[ownId]` failed with [e], as the connect form says it. */
    private fun ownIdCheckError(
        ownId: String,
        e: IntervalsApiException,
    ): String =
        if (e.status in REJECTED_STATUSES) {
            "intervals.icu refused these athlete ids: $ownId (HTTP ${e.status})"
        } else {
            "Could not check athlete $ownId: ${e.message}"
        }

    /** Whether `GET /athlete/[id]` succeeds with this client's key. */
    private suspend fun IntervalsClient.canRead(id: String): Boolean =
        try {
            getAthlete(id)
            true
        } catch (e: IntervalsApiException) {
            false
        }

    /**
     * Saves [ownId] as the owner, keeping the coached athletes saved for that owner and dropping those saved for
     * another; on failure puts back [previousKey], or removes the just-stored key when the store held none, so a failed
     * connect leaves the previous connection as it was.
     */
    private suspend fun persistIds(
        ownId: String,
        names: Map<String, String>,
        previousKey: String?,
        account: String,
        oauth: Boolean,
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
                                oauthSignIn = oauth,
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
                        services.secretStore.write(account, previousKey)
                    } else {
                        services.secretStore.delete(account)
                    }
                }
                failure.message
            } catch (e: SecretStoreException) {
                val credential = if (oauth) "OAuth token" else "API key"
                "${failure.message}; restoring the previous $credential in the secret store also failed: ${e.message}"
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

    /**
     * Stops the previous session's work, the add-athlete lookup with it, then opens [session] with the add-athlete
     * fields cleared and closes the previous session's client. The work ends before [work] moves on, as [endWork] ends
     * only the current session's work, so nothing tied to the previous key outlives it.
     */
    private suspend fun replaceSession(
        session: AthleteSession,
        oauth: Boolean = false,
    ) {
        val previous = state.value.session
        if (previous != null) endWork(previous)
        work = session to SupervisorJob()
        mutableState.update {
            it.copy(
                session = session,
                oauth = oauth,
                oauthRevoked = false,
                apiKeyInput = Secret(""),
                error = null,
                addAthleteInput = "",
                lookupName = null,
                lookupError = null,
                athleteError = null,
            )
        }
        previous?.close()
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

        private const val EMPTY_KEY_MESSAGE = "API key must not be empty"

        /** Why a connect or key replace wrote nothing: the key already stored could not be read, so it could not be put back. */
        internal const val UNREADABLE_KEY_MESSAGE = "Could not read the API key already in the secret store, so the new key was not saved"

        private const val INVALID_ATHLETE_ID_MESSAGE = "Athlete id must be i followed by digits, for example i123456"

        private const val WRITE_RUNNING_KEY_MESSAGE = "A plan write is still running. Replace the key once it finishes."

        /** What the add-athlete lookup and the add take for an athlete id. */
        private val ATHLETE_ID = Regex("i\\d+")
    }
}
