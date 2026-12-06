package com.runningcoach.data

import kotlin.jvm.JvmInline

/** Secret-store account under which the intervals.icu API key is kept. */
const val API_KEY_ACCOUNT = "intervals-api-key"

/** Secret-store account under which an OAuth token is kept. */
const val OAUTH_TOKEN_ACCOUNT = "intervals-oauth-token"

/** Holds secrets outside app preferences. */
interface SecretStore {
    /** Where the secrets are kept, as Settings names it. */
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

/** A secret held in memory; `toString()` never reveals it, so a data class holding one never logs it. */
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
