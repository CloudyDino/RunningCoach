package com.runningcoach.data

import com.runningcoach.app.PreferencesException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/** A string key-value area: the browser's `sessionStorage` or `localStorage`, or a test stand-in. Any call may throw. */
internal interface KeyValueStore {
    fun get(key: String): String?

    fun set(
        key: String,
        value: String,
    )

    fun remove(key: String)
}

/** `globalThis[area]`, where [area] is `sessionStorage` or `localStorage`. */
internal class WebStorage(
    private val area: String,
) : KeyValueStore {
    override fun get(key: String): String? = storageGet(area, key)

    override fun set(
        key: String,
        value: String,
    ) = storageSet(area, key, value)

    override fun remove(key: String) = storageRemove(area, key)
}

private fun storageGet(
    area: String,
    key: String,
): String? = js("globalThis[area].getItem(key)")

private fun storageSet(
    area: String,
    key: String,
    value: String,
): Unit = js("globalThis[area].setItem(key, value)")

private fun storageRemove(
    area: String,
    key: String,
): Unit = js("globalThis[area].removeItem(key)")

/**
 * Browser credentials and the account's ids, kept in [session] (the tab's `sessionStorage`, gone when the tab closes)
 * and, only once the user opts in to [remember], also in [persistent] (`localStorage`, until they disconnect or opt
 * out). Opting out removes every persistent copy at once. Same-origin scripts can read both areas, so this is weaker
 * than a keychain; the connect form says so. Nothing here logs or exports a secret.
 */
internal class BrowserCredentialStore(
    private val session: KeyValueStore,
    private val persistent: KeyValueStore,
) : SecretStore,
    CredentialChoice {
    override val locationLabel: String
        get() = if (remember) "browser storage (remembered)" else "this tab's session storage"

    /** False, never remembering, when the flag cannot be read. */
    override val remember: Boolean
        get() =
            try {
                persistent.get(REMEMBER_KEY) == "true"
            } catch (e: Throwable) {
                false
            }

    override fun read(account: String): String? = guarded { session.get(secretKey(account)) ?: rememberedOrNull(secretKey(account)) }

    override fun write(
        account: String,
        secret: String,
    ) = guarded { keep(secretKey(account), secret) }

    override fun delete(account: String) =
        guarded {
            session.remove(secretKey(account))
            persistent.remove(secretKey(account))
        }

    override fun setRemember(remember: Boolean) =
        guarded {
            if (remember) {
                persistent.set(REMEMBER_KEY, "true")
                for (key in KEYS) session.get(key)?.let { persistent.set(key, it) }
            } else {
                for (key in KEYS) persistent.remove(key)
                persistent.remove(REMEMBER_KEY)
            }
        }

    /** The saved owner, coached athletes, names and sign-in kind, as preferences holding only those. */
    fun loadAccount(): AppPreferences = preferences { readAccount()?.toPreferences() ?: AppPreferences() }

    /** Applies [transform] to the saved account; an account without an owner is removed from both areas. */
    fun updateAccount(transform: (AppPreferences) -> AppPreferences): AppPreferences =
        preferences {
            val next = transform(readAccount()?.toPreferences() ?: AppPreferences())
            val owner = next.ownerAthleteId
            if (owner == null) {
                session.remove(ACCOUNT_KEY)
                persistent.remove(ACCOUNT_KEY)
                AppPreferences()
            } else {
                val account = StoredAccount(owner, next.coachedAthleteIds, next.athleteNames, next.oauthSignIn)
                keep(ACCOUNT_KEY, IntervalsJson.encodeToString(StoredAccount.serializer(), account))
                account.toPreferences()
            }
        }

    private fun keep(
        key: String,
        value: String,
    ) {
        session.set(key, value)
        if (remember) persistent.set(key, value) else persistent.remove(key)
    }

    private fun rememberedOrNull(key: String): String? = if (remember) persistent.get(key) else null

    /** Unreadable account data holds only ids, so it is dropped rather than block every later sign-in. */
    private fun readAccount(): StoredAccount? {
        val text = session.get(ACCOUNT_KEY) ?: rememberedOrNull(ACCOUNT_KEY) ?: return null
        return try {
            IntervalsJson.decodeFromString(StoredAccount.serializer(), text).takeIf { it.ownerId.isNotBlank() }
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun <T> guarded(action: () -> T): T =
        try {
            action()
        } catch (e: SecretStoreException) {
            throw e
        } catch (e: Throwable) {
            throw SecretStoreException(STORAGE_UNAVAILABLE, e)
        }

    private fun <T> preferences(action: () -> T): T =
        try {
            action()
        } catch (e: Throwable) {
            throw PreferencesException(STORAGE_UNAVAILABLE, e)
        }

    @Serializable
    private class StoredAccount(
        val ownerId: String,
        val coachedIds: List<String> = emptyList(),
        val names: Map<String, String> = emptyMap(),
        val oauth: Boolean = false,
    ) {
        fun toPreferences() =
            AppPreferences(ownerAthleteId = ownerId, coachedAthleteIds = coachedIds, athleteNames = names, oauthSignIn = oauth)
    }

    companion object {
        private const val PREFIX = "runningcoach.signin."
        const val REMEMBER_KEY = "${PREFIX}remember"
        const val ACCOUNT_KEY = "${PREFIX}account"

        fun secretKey(account: String) = "${PREFIX}secret.$account"

        private val KEYS = listOf(secretKey(API_KEY_ACCOUNT), secretKey(OAUTH_TOKEN_ACCOUNT), ACCOUNT_KEY)

        private const val STORAGE_UNAVAILABLE = "Browser storage is unavailable; allow site data for this page, or try another browser"
    }
}
