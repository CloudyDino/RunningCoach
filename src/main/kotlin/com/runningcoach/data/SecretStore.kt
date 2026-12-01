package com.runningcoach.data

import com.github.javakeyring.Keyring
import com.github.javakeyring.PasswordAccessException

/** Secret-store account under which the intervals.icu API key is kept. */
const val API_KEY_ACCOUNT = "intervals-api-key"

/** Holds secrets outside every app file; there is deliberately no plaintext-file implementation. */
interface SecretStore {
    /** Returns the secret stored for [account], or null when there is none. */
    fun read(account: String): String?

    fun write(
        account: String,
        secret: String,
    )

    fun delete(account: String)
}

/** The secret store could not be used; the message never contains the secret. */
class SecretStoreException(
    message: String,
    cause: Throwable?,
) : Exception(message, cause)

/** [SecretStore] backed by the OS keychain, Windows Credential Manager or freedesktop Secret Service. */
class KeyringSecretStore(
    private val service: String,
) : SecretStore {
    // Every backend reports a missing entry as PasswordAccessException, so it is indistinguishable from a denied read.
    override fun read(account: String): String? =
        withKeyring {
            try {
                it.getPassword(service, account)
            } catch (e: PasswordAccessException) {
                null
            }
        }

    override fun write(
        account: String,
        secret: String,
    ) = withKeyring { it.setPassword(service, account, secret) }

    override fun delete(account: String) = withKeyring { it.deletePassword(service, account) }

    private fun <T> withKeyring(action: (Keyring) -> T): T =
        try {
            Keyring.create().use(action)
        } catch (e: Exception) {
            throw SecretStoreException("OS secret store unavailable: ${e.message}", e)
        }
}
