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
 * Browser credentials and the account's ids as one [Record] per storage area: the tab's [session] (`sessionStorage`,
 * gone when the tab closes) and, only once the user opts in to [remember], also [persistent] (`localStorage`). A tab
 * reads its own session record, or the remembered one when its session holds none, and never mixes the two. A
 * credential belongs to the owner it was saved with, so one that does not match the record's account reads as signed
 * out. Signing out leaves nothing in [persistent] that identifies the account but coached athletes' names, and opting
 * out removes the remembered record at once. Same-origin scripts can read both areas, so this is weaker than a
 * keychain. Nothing here logs or exports a secret.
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

    /** The working credential saved under [account] for the record's own owner; null when there is none or they do not match. */
    override fun read(account: String): String? =
        guarded {
            current()
                ?.takeIf { it.signedIn }
                ?.secret
                ?.takeIf { it.account == account }
                ?.value
        }

    /**
     * Saves [secret] as pending: it replaces the working credential only when the next [updateAccount] confirms it for
     * the owner it names. Until then the current credential keeps working, so a connect whose account save fails, and
     * puts the previous credential back, leaves the tab as it was.
     */
    override fun write(
        account: String,
        secret: String,
    ) = guarded { save((current() ?: Record()).copy(pending = StoredSecret(account, secret, ownerId = null))) }

    /**
     * Removes the credential, as signing out does. This tab keeps its account ids to prefill the form; the remembered
     * record keeps only the coached athletes' names, so nothing there identifies the account while signed out.
     */
    override fun delete(account: String): Unit =
        guarded {
            val record = current() ?: return@guarded
            val signedOut =
                record.copy(
                    secret = record.secret?.takeIf { it.account != account },
                    pending = record.pending?.takeIf { it.account != account },
                )
            session.set(RECORD_KEY, encode(signedOut))
            if (remember) persistent.set(RECORD_KEY, encode(signedOut.anonymous())) else persistent.remove(RECORD_KEY)
        }

    /**
     * Opting in copies this tab's record only while it holds a working credential; a signed-out tab's record is reduced
     * to the coached athletes' names first, so ticking the box never stores an account without a sign-in.
     */
    override fun setRemember(remember: Boolean): Unit =
        guarded {
            if (remember) {
                persistent.set(REMEMBER_KEY, "true")
                val record = decode(session.get(RECORD_KEY))
                if (record != null) persistent.set(RECORD_KEY, encode(if (record.signedIn) record else record.anonymous()))
            } else {
                persistent.remove(RECORD_KEY)
                persistent.remove(REMEMBER_KEY)
            }
        }

    /** The saved owner, coached athletes, names and sign-in kind, as preferences holding only those. */
    fun loadAccount(): AppPreferences = preferences { (current() ?: Record()).toPreferences() }

    /**
     * Applies [transform] to the saved account and binds an unbound credential to its owner; an account without an owner
     * is removed from both areas, its credential and names with it.
     */
    fun updateAccount(transform: (AppPreferences) -> AppPreferences): AppPreferences =
        preferences {
            val record = current() ?: Record()
            val next = transform(record.toPreferences())
            val owner = next.ownerAthleteId
            if (owner == null) {
                session.remove(RECORD_KEY)
                persistent.remove(RECORD_KEY)
                AppPreferences()
            } else {
                val secret = record.pending?.copy(ownerId = owner) ?: record.secret
                val saved = Record(owner, next.coachedAthleteIds, next.athleteNames, next.oauthSignIn, secret)
                save(saved)
                saved.toPreferences()
            }
        }

    /** This tab's record, or the remembered one when the tab has none; unreadable data reads as none. */
    private fun current(): Record? = decode(session.get(RECORD_KEY)) ?: if (remember) decode(persistent.get(RECORD_KEY)) else null

    /** A pending credential stays in this tab; it is remembered only once confirmed with its owner. */
    private fun save(record: Record) {
        session.set(RECORD_KEY, encode(record))
        if (remember) persistent.set(RECORD_KEY, encode(record.copy(pending = null))) else persistent.remove(RECORD_KEY)
    }

    private fun encode(record: Record) = IntervalsJson.encodeToString(Record.serializer(), record)

    private fun decode(text: String?): Record? =
        try {
            text?.let { IntervalsJson.decodeFromString(Record.serializer(), it) }
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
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

    /** A credential and the owner it was confirmed for; a pending one has no [ownerId] until [updateAccount] confirms it. */
    @Serializable
    private data class StoredSecret(
        val account: String,
        val value: String,
        val ownerId: String?,
    ) {
        override fun toString(): String = "StoredSecret(account=$account, ***)"
    }

    /** One area's sign-in: the account, its working credential and one awaiting confirmation, always stored together. */
    @Serializable
    private data class Record(
        val ownerId: String? = null,
        val coachedIds: List<String> = emptyList(),
        val names: Map<String, String> = emptyMap(),
        val oauth: Boolean = false,
        val secret: StoredSecret? = null,
        val pending: StoredSecret? = null,
    ) {
        /** Whether the working credential belongs to this record's owner. */
        val signedIn: Boolean get() = secret != null && !ownerId.isNullOrBlank() && secret.ownerId == ownerId

        /** Only the coached athletes' names: nothing that identifies the account or signs in. */
        fun anonymous() = Record(names = names - ownerId.orEmpty())

        fun toPreferences() =
            AppPreferences(
                ownerAthleteId = ownerId?.takeIf { it.isNotBlank() },
                coachedAthleteIds = if (ownerId.isNullOrBlank()) emptyList() else coachedIds,
                athleteNames = names,
                oauthSignIn = oauth,
            )
    }

    companion object {
        private const val PREFIX = "runningcoach.signin."
        const val REMEMBER_KEY = "${PREFIX}remember"
        const val RECORD_KEY = "${PREFIX}record"

        private const val STORAGE_UNAVAILABLE = "Browser storage is unavailable; allow site data for this page, or try another browser"
    }
}
