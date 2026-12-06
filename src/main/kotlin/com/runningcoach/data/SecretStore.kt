package com.runningcoach.data

import com.github.javakeyring.Keyring
import com.github.javakeyring.PasswordAccessException

/** Secret-store account under which the intervals.icu API key is kept. */
const val API_KEY_ACCOUNT = "intervals-api-key"
const val OAUTH_TOKEN_ACCOUNT = "intervals-oauth-token"

/** Holds secrets outside every app file; there is deliberately no plaintext-file implementation. */
interface SecretStore {
    /** Where the secrets are kept, as Settings names it: "macOS Keychain", for example. */
    val locationLabel: String

    /** Returns the secret stored for [account], or null when there is none. */
    fun read(account: String): String?

    fun write(
        account: String,
        secret: String,
    )

    /** Removes the secret stored for [account]; does nothing when there is none. */
    fun delete(account: String)
}

/** A secret held in memory, such as a typed API key; `toString()` never reveals it, so a data class holding one never logs it. */
@JvmInline
value class Secret(
    val value: String,
) {
    override fun toString(): String = "***"
}

/** The secret store could not be used; the message never contains the secret. */
class SecretStoreException(
    message: String,
    cause: Throwable?,
) : Exception(message, cause)

/** [SecretStore] backed by the OS keychain, Windows Credential Manager or freedesktop Secret Service. */
class KeyringSecretStore internal constructor(
    private val service: String,
    private val openKeyring: () -> Keyring,
) : SecretStore {
    constructor(service: String) : this(service, Keyring::create)

    override val locationLabel: String = secretStoreLocation(System.getProperty("os.name"))

    // A missing entry is a normal result (null / nothing to delete); a denied or failed access is an error.
    override fun read(account: String): String? = withKeyring { keyring -> missingAsNull { keyring.getPassword(service, account) } }

    override fun write(
        account: String,
        secret: String,
    ) = withKeyring { it.setPassword(service, account, secret) }

    override fun delete(account: String) {
        withKeyring { keyring -> missingAsNull { keyring.deletePassword(service, account) } }
    }

    private fun <T> missingAsNull(action: () -> T): T? =
        try {
            action()
        } catch (e: PasswordAccessException) {
            if (isMissingEntry(e)) null else throw e
        }

    private fun <T> withKeyring(action: (Keyring) -> T): T =
        try {
            openKeyring().use(action)
        } catch (e: Exception) {
            throw SecretStoreException("OS secret store unavailable: ${e.message}", e)
        }
}

/** The OS secret store java-keyring uses on [osName], as the user knows it. */
internal fun secretStoreLocation(osName: String): String {
    val os = osName.lowercase()
    return when {
        os.startsWith("mac") -> "macOS Keychain"
        os.startsWith("windows") -> "Windows Credential Manager"
        else -> "Secret Service"
    }
}

/**
 * java-keyring 1.0.4 throws [PasswordAccessException] both for a missing entry and for a denied or failed access;
 * only these backend messages mean the entry does not exist.
 */
private val MISSING_ENTRY_MESSAGES =
    listOf(
        // macOS keychain and freedesktop Secret Service; macOS delete wraps it as "No password to delete. No stored …".
        Regex("""No stored credentials match """),
        // Legacy macOS keychain: errSecItemNotFound.
        Regex("""could not be found in the keychain"""),
        // Windows Credential Manager: ERROR_NOT_FOUND, or a credential without a blob.
        Regex("""^Error code 1168$"""),
        Regex("""^Password not Found$"""),
        // KWallet.
        Regex("""\bnot in wallet$"""),
    )

internal fun isMissingEntry(e: PasswordAccessException): Boolean {
    val message = e.message ?: return false
    return MISSING_ENTRY_MESSAGES.any { it.containsMatchIn(message) }
}
