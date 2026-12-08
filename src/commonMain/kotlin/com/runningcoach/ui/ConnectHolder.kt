package com.runningcoach.ui

import com.runningcoach.app.AthleteSelection
import com.runningcoach.app.ConnectedSession
import com.runningcoach.app.CoordinatorLock
import com.runningcoach.app.PreferencesException
import com.runningcoach.data.API_KEY_ACCOUNT
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteDto
import com.runningcoach.data.CredentialChoice
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.OAUTH_TOKEN_ACCOUNT
import com.runningcoach.data.OAuthAuthorization
import com.runningcoach.data.Secret
import com.runningcoach.data.SecretStore
import com.runningcoach.data.SecretStoreException
import com.runningcoach.oauth.OAUTH_SCOPES
import com.runningcoach.oauth.OAUTH_SIGN_IN_EXPIRED
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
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
import kotlinx.io.IOException
import kotlin.concurrent.Volatile

/**
 * The connect form and, once connected, the live [session]; [apiKeyInput] is a [Secret], so `toString()` never reveals
 * it. [starting] is true until [SignInHolder.restore] has decided whether a stored connection exists, so the form never
 * flashes on a launch that reconnects. [loggingOut] is true from the moment a logout starts until it ends.
 * [athleteNames] maps athlete ids to their intervals.icu names. [addAthleteInput], [athleteError] and [athleteBusy]
 * belong to adding and removing coached athletes, which only Settings does: the connect form never edits the coached
 * list. [lookupName] is the name the add-athlete lookup found for the id typed now, and [lookupError] why it found none.
 * [replacingKey], [keyError] and [keyReplaced] belong to replacing the API key. [oauth] records the credential type,
 * [oauthConnecting] tracks an in-progress sign-in, and [oauthRevoked] prevents a repeated revocation after deletion fails.
 * [rememberCredentials] is the browser's opt-in to keep credentials after the tab closes; desktop never offers it.
 */
data class SignInState<S : ConnectedSession>(
    val apiKeyInput: Secret = Secret(""),
    val ownIdInput: String = "",
    val saving: Boolean = false,
    val oauthConnecting: Boolean = false,
    val error: String? = null,
    val session: S? = null,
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
    val rememberCredentials: Boolean = false,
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
 *
 * The [platform] supplies where credentials and the account's ids are kept and how a session opens; [authorizeOAuth]
 * obtains an authorization code (desktop: a loopback redirect; browser: a full-page redirect that never returns, its
 * callback later passed to [finishOAuth]).
 */
open class SignInHolder<S : ConnectedSession>(
    private val platform: ConnectPlatform<S>,
    private val scope: CoroutineScope,
    private val oauthClientId: String,
    private val authorizeOAuth: suspend (String) -> OAuthAuthorization,
) {
    private val mutableState =
        MutableStateFlow(SignInState<S>(starting = true, rememberCredentials = platform.credentialChoice?.remember == true))
    val state: StateFlow<SignInState<S>> = mutableState.asStateFlow()
    private val clears = MutableStateFlow(0)

    /** How many times a logout has removed all local data; display settings follow it back to their defaults. */
    val localDataCleared: StateFlow<Int> = clears.asStateFlow()

    /** The current session and the job its work runs under; not a child of [scope], so it never holds that scope open. */
    @Volatile
    private var work: Pair<S, CompletableJob>? = null

    /** The add-athlete lookup for the input as it stands; a newer input cancels it. */
    private var lookup: Job? = null
    private var oauthJob: Job? = null
    private val oauthLock = CoordinatorLock()

    /** Where the API key is kept, as Settings names it. */
    val keyLocation: String get() = platform.secretStore.locationLabel

    /** Where local data is kept, as a person names it: "this computer" or "this browser". */
    val deviceName: String get() = platform.deviceName

    /** Whether the user may choose to keep credentials beyond this session, with [setRememberCredentials]. */
    val offersRemember: Boolean get() = platform.credentialChoice != null

    fun onApiKey(v: String) = mutableState.update { it.copy(apiKeyInput = Secret(v)) }

    fun onOwnId(v: String) = mutableState.update { it.copy(ownIdInput = v) }

    fun dismissOAuthRevokeWarning() = mutableState.update { it.copy(oauthRevokeWarning = null) }

    /** Signs in with intervals.icu OAuth: [authorizeOAuth] gets a code, which is exchanged once and connected. */
    fun signInOAuth(): Job = startOAuth { authorizeOAuth(oauthClientId) }

    /**
     * Exchanges an [authorization] a browser redirect returned, which the caller has already matched to its state, and
     * connects exactly as [signInOAuth] does after its own authorization.
     */
    fun finishOAuth(authorization: OAuthAuthorization): Job = startOAuth { authorization }

    /**
     * Starts the browser app: finishes an OAuth [redirect] that returned to this page, or, with none or a refused one,
     * restores the saved connection and shows why the redirect was refused.
     */
    fun resume(redirect: OAuthRedirect?): Job =
        when (redirect) {
            is OAuthRedirect.Authorized -> finishOAuth(redirect.authorization)
            is OAuthRedirect.Refused ->
                scope.launch {
                    restore().join()
                    mutableState.update { if (it.session == null && it.error == null) it.copy(error = redirect.message) else it }
                }
            null -> restore()
        }

    /**
     * Chooses whether credentials outlive the browser session. Turning it off removes every remembered copy at once;
     * the current session stays connected until the tab closes.
     */
    fun setRememberCredentials(remember: Boolean): Job {
        val choice = platform.credentialChoice ?: return finishedJob()
        return scope.launch {
            try {
                io { choice.setRemember(remember) }
                mutableState.update { it.copy(rememberCredentials = remember) }
            } catch (e: SecretStoreException) {
                fail("Could not change where your sign-in is kept: ${e.message}")
                mutableState.update { it.copy(rememberCredentials = choice.remember) }
            }
        }
    }

    private fun startOAuth(authorize: suspend () -> OAuthAuthorization): Job {
        if (oauthClientId.isBlank()) {
            fail("OAuth is not configured in this build. Use an API key, or ask the app distributor to configure its public client id.")
            return finishedJob()
        }
        if (!claim({ it.saving || it.oauthConnecting }) { it.copy(oauthConnecting = true, error = null, starting = false) }) {
            return finishedJob()
        }
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                var claimedSaving = false
                var issuedToken: String? = null
                var connected = false
                try {
                    val authorization = authorize()
                    val token =
                        withContext(platform.ioDispatcher) {
                            withTimeoutOrNull(30_000) {
                                platform.clientFor("").use {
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
                                oauthLock.withLock {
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
                        val revoked = withContext(NonCancellable) { platform.clientFor(tokenToRevoke, true).use { revoke(it) } }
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
        oauthLock.withLock {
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
        val session = state.value.session ?: return finishedJob()
        val id = v.trim()
        if (!ATHLETE_ID.matches(id)) return finishedJob()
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
    fun sessionScope(session: S): CoroutineScope {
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
            return finishedJob()
        }
        if (!claim({ it.saving }) { it.copy(saving = true, error = null, starting = false) }) return finishedJob()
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
     * Reconnects with the saved ids and the key from the OS secret store; sends no request. [SignInState.starting]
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
                platform.loadAccount()
            } catch (e: PreferencesException) {
                return fail(e.message)
            }
        val ownId = prefs.ownerAthleteId ?: return
        mutableState.update { it.copy(ownIdInput = ownId, athleteNames = prefs.athleteNames) }
        val oauth = prefs.oauthSignIn
        val key =
            try {
                io { platform.secretStore.read(if (oauth) OAUTH_TOKEN_ACCOUNT else API_KEY_ACCOUNT) }
            } catch (e: SecretStoreException) {
                val credential = if (oauth) "OAuth token" else "API key"
                return fail("Could not read the $credential from the secret store: ${e.message}")
            } ?: return
        replaceSession(
            platform.openSession(platform.clientFor(key, oauth), ownId, AthleteSelection.athleteIds(ownId, prefs.coachedAthleteIds)) {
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
        val session = state.value.session ?: return finishedJob()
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
     * Adds the coached athlete typed in [SignInState.addAthleteInput] once `GET /athlete/{id}` confirms the key can
     * read them; persists the id and name, lists them in the session and clears the input. The lookup's answer is that
     * check when it has found the typed athlete; otherwise the pending lookup is dropped and the add checks the athlete
     * itself. Nothing changes when the id is not an athlete id, already listed or refused, or while another athlete
     * edit or a logout is running.
     */
    fun addCoached(): Job {
        lookup?.cancel()
        val current = state.value
        val session = current.session ?: return finishedJob()
        val id = current.addAthleteInput.trim()
        val inputError =
            when {
                !ATHLETE_ID.matches(id) -> INVALID_ATHLETE_ID_MESSAGE
                id in session.athleteIds -> "${current.nameOf(id)} is already listed"
                else -> null
            }
        if (inputError != null) {
            mutableState.update { if (it.athleteBusy) it else it.copy(athleteError = inputError) }
            return finishedJob()
        }
        // Any input change clears lookupName, so a found name is always the typed id's; the lookup shows the id itself
        // for an athlete without a name.
        val found = current.lookupName
        if (!claimAthleteEdit()) return finishedJob()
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
            OAUTH_SIGN_IN_EXPIRED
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
     * can read them, and [SignInState.keyReplaced] confirms the change. A refused or failed check keeps the current key
     * and session and sets [SignInState.keyError]. Refused while a plan write runs, and no write can start until the
     * replace ends; does nothing while a replace or a logout is already running.
     */
    fun replaceKey(newKey: String): Job {
        val session = state.value.session ?: return finishedJob()
        if (state.value.oauth) {
            mutableState.update { it.copy(keyError = "Disconnect OAuth before using an API key.") }
            return finishedJob()
        }
        val key = newKey.trim()
        if (key.isEmpty()) {
            mutableState.update { it.copy(keyError = EMPTY_KEY_MESSAGE) }
            return finishedJob()
        }
        if (!claim({ it.replacingKey || it.loggingOut }) { it.copy(replacingKey = true, keyError = null, keyReplaced = false) }) {
            return finishedJob()
        }
        // The session ends with its key, so a write must never be running on it.
        if (!session.writes.close()) {
            mutableState.update { it.copy(replacingKey = false, keyError = WRITE_RUNNING_KEY_MESSAGE) }
            return finishedJob()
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
                                if (RESTORE_FAILED in e) {
                                    "${e.trimEnd('.')}. The current key may be lost when the app restarts; connect again if asked."
                                } else {
                                    "${e.trimEnd('.')}. The current key is kept."
                                }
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
        val session = state.value.session ?: return finishedJob()
        if (id == session.ownerId || id !in session.athleteIds) return finishedJob()
        if (id in session.writes.inFlight.value) {
            mutableState.update {
                it.copy(athleteError = "A plan write for ${it.nameOf(id)} is still running; remove them once it finishes.")
            }
            return finishedJob()
        }
        if (!claimAthleteEdit()) return finishedJob()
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
     * [clearLocalData] everything local is removed, display settings included, so the app is back to its defaults
     * ([localDataCleared]); otherwise the athletes and settings stay for the next connect. Refused, with the reason in [SignInState.error], while a plan write is
     * running, so a write is never cut off halfway, and while the key is being replaced (it is not queued); a failed key
     * credential deletion keeps the session and reports the error.
     */
    fun logout(clearLocalData: Boolean): Job {
        val current = state.value
        val session = current.session ?: return finishedJob()
        if (current.loggingOut) return finishedJob()
        if (current.replacingKey) {
            mutableState.update { it.copy(error = REPLACING_KEY_LOGOUT_MESSAGE) }
            return finishedJob()
        }
        // Closing the write gate refuses any later write, so none can start while the logout runs.
        if (!session.writes.close()) {
            mutableState.update { it.copy(error = WRITE_RUNNING_LOGOUT_MESSAGE) }
            return finishedJob()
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
                io { platform.secretStore.delete(if (current.oauth) OAUTH_TOKEN_ACCOUNT else API_KEY_ACCOUNT) }
            } catch (e: SecretStoreException) {
                if (!current.oauth || revokeFailed) session.writes.reopen()
                mutableState.update {
                    val credential = if (current.oauth) "OAuth token" else "API key"
                    it.copy(loggingOut = false, error = "Could not remove the $credential from the secret store: ${e.message}. Try again.")
                }
                return@launch
            }
            endWork(session)
            val prefsError = if (clearLocalData) savePrefs { AppPreferences() } else null
            val forgetError = if (clearLocalData) forgetRemembered() else null
            val additionalError =
                if (clearLocalData) {
                    try {
                        platform.clearAdditionalLocalData(session.ownerId)
                        null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        "Could not remove browser plan history. Close other tabs and try again."
                    }
                } else {
                    null
                }
            session.close()
            if (clearLocalData) clears.update { it + 1 }
            val warning =
                if (revokeFailed) {
                    "Token removed from ${platform.deviceName}, but access could not be revoked. Revoke RunningCoach in intervals.icu Settings → Apps."
                } else {
                    null
                }
            val error = listOfNotNull(prefsError, forgetError, additionalError, warning).joinToString(" ").ifEmpty { null }
            val remember = platform.credentialChoice?.remember == true
            mutableState.value =
                if (clearLocalData) {
                    SignInState(error = error, oauthRevokeWarning = state.value.oauthRevokeWarning, rememberCredentials = remember)
                } else {
                    SignInState(
                        ownIdInput = session.ownerId,
                        athleteNames = state.value.athleteNames,
                        error = error,
                        oauthRevokeWarning = state.value.oauthRevokeWarning,
                        rememberCredentials = remember,
                    )
                }
        }
    }

    /** With local data removed, a browser also stops remembering credentials; returns the user-facing error, or null. */
    private suspend fun forgetRemembered(): String? {
        val choice = platform.credentialChoice ?: return null
        return try {
            io { choice.setRemember(false) }
            null
        } catch (e: SecretStoreException) {
            "Could not clear the remembered sign-in from ${platform.deviceName}: ${e.message}"
        }
    }

    private suspend fun revoke(client: IntervalsClient): Boolean =
        try {
            withContext(platform.ioDispatcher) {
                withTimeoutOrNull(3_000) {
                    client.revokeOAuth()
                    true
                } ?: false
            }
        } catch (e: IntervalsApiException) {
            platform.logger("Could not revoke OAuth access: ${e.message}")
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
        val client = platform.clientFor(key, oauth)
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
                    io { platform.secretStore.read(account) }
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
                    io { platform.secretStore.write(account, key) }
                } catch (e: SecretStoreException) {
                    val credential = if (oauth) "OAuth token" else "API key"
                    return@withContext "Could not save the $credential to the secret store: ${e.message}"
                }
                val saved = persistIds(ownId, names, previousKey, account, oauth).getOrElse { return@withContext it.message }
                mutableState.update { it.copy(athleteNames = it.athleteNames + names) }
                val session =
                    platform.openSession(client, ownId, AthleteSelection.athleteIds(ownId, saved.coachedAthleteIds)) {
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
                    platform.updateAccount {
                        val coached = if (it.ownerAthleteId == ownId) it.coachedAthleteIds else emptyList()
                        it.copy(
                            ownerAthleteId = ownId,
                            coachedAthleteIds = AthleteSelection.athleteIds(ownId, coached).drop(1),
                            athleteNames = it.athleteNames + names,
                            oauthSignIn = oauth,
                        )
                    },
                )
            } catch (e: PreferencesException) {
                e
            }
        val message =
            try {
                io {
                    if (previousKey != null) {
                        platform.secretStore.write(account, previousKey)
                    } else {
                        platform.secretStore.delete(account)
                    }
                }
                failure.message
            } catch (e: SecretStoreException) {
                val credential = if (oauth) "OAuth token" else "API key"
                "${failure.message}; restoring the previous $credential $RESTORE_FAILED: ${e.message}"
            }
        return Result.failure(IllegalStateException(message, failure))
    }

    private suspend fun <T> io(block: () -> T): T = withContext(platform.ioDispatcher) { block() }

    /** Updates the preferences file; returns the user-facing error, or null once saved. */
    private suspend fun savePrefs(transform: (AppPreferences) -> AppPreferences): String? =
        try {
            platform.updateAccount(transform)
            null
        } catch (e: PreferencesException) {
            e.message
        }

    /** Updates a cache in the preferences file; a failure only loses the cache, so it is logged, not shown. */
    private suspend fun savePrefsQuietly(transform: (AppPreferences) -> AppPreferences) {
        savePrefs(transform)?.let(platform.logger)
    }

    private fun AthleteDto.displayName(): String? = name?.trim()?.takeIf { it.isNotEmpty() }

    /** Whether [session] is still the live session and not logging out. */
    private fun isCurrent(session: S): Boolean = state.value.let { it.session === session && !it.loggingOut }

    /**
     * Stops the previous session's work, the add-athlete lookup with it, then opens [session] with the add-athlete
     * fields cleared and closes the previous session's client. The work ends before [work] moves on, as [endWork] ends
     * only the current session's work, so nothing tied to the previous key outlives it.
     */
    private suspend fun replaceSession(
        session: S,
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
    private suspend fun endWork(session: S) {
        val ending = work?.takeIf { it.first === session } ?: return
        work = null
        ending.second.cancelAndJoin()
    }

    /** Marks an athlete edit as running; false, changing nothing, while one already runs or the session is logging out. */
    private fun claimAthleteEdit(): Boolean =
        claim({ it.athleteBusy || it.loggingOut }) { it.copy(athleteBusy = true, athleteError = null) }

    /** Applies [mark] unless [busy] holds, atomically; true when it was applied. */
    private fun claim(
        busy: (SignInState<S>) -> Boolean,
        mark: (SignInState<S>) -> SignInState<S>,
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

        /** How a failed connect says the previous credential could not be put back. */
        private const val RESTORE_FAILED = "in the secret store also failed"

        private const val WRITE_RUNNING_KEY_MESSAGE = "A plan write is still running. Replace the key once it finishes."

        /** What the add-athlete lookup and the add take for an athlete id. */
        private val ATHLETE_ID = Regex("i\\d+")
    }
}

/** What [SignInHolder] needs from its platform: where credentials and account ids live, and how sessions open. */
interface ConnectPlatform<S : ConnectedSession> {
    val secretStore: SecretStore

    /** Present where the user chooses whether credentials outlive the session (the browser); null on desktop. */
    val credentialChoice: CredentialChoice? get() = null

    /** Where a removed token was kept, as a warning names it: "this computer". */
    val deviceName: String get() = "this computer"

    /** Runs blocking secret-store work. */
    val ioDispatcher: CoroutineDispatcher
    val logger: (String) -> Unit

    /** A new intervals.icu client; the caller owns and closes it. */
    fun clientFor(
        key: String,
        oauth: Boolean = false,
    ): IntervalsClient

    /** A session on [client] that it then owns; [athleteName] names an athlete for its messages. */
    fun openSession(
        client: IntervalsClient,
        ownerId: String,
        athleteIds: List<String>,
        athleteName: (String) -> String,
    ): S

    /** The saved owner, coached athletes, names and sign-in kind; throws [PreferencesException]. */
    suspend fun loadAccount(): AppPreferences

    /** Changes the saved account with [transform] and returns the saved result; throws [PreferencesException]. */
    suspend fun updateAccount(transform: (AppPreferences) -> AppPreferences): AppPreferences

    /** Removes platform-specific plan history only after an explicit request to clear local data. */
    suspend fun clearAdditionalLocalData(ownerId: String) = Unit
}

/** What a browser OAuth redirect brought back to the page, already checked against the state it was sent with. */
sealed interface OAuthRedirect {
    class Authorized(
        val authorization: OAuthAuthorization,
    ) : OAuthRedirect {
        override fun toString(): String = "Authorized(***)"
    }

    /** A redirect that must not be exchanged; [message] says why, for the connect form. */
    class Refused(
        val message: String,
    ) : OAuthRedirect
}

private fun finishedJob(): Job = Job().apply { complete() }
