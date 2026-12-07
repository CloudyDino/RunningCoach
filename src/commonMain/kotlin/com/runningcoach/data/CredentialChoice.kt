package com.runningcoach.data

/**
 * A browser's choice of how long credentials are kept: by default only for the tab's session, or, once the user opts
 * in, until they disconnect. Turning it off removes every remembered copy.
 */
interface CredentialChoice {
    val remember: Boolean

    /** Throws [SecretStoreException] when browser storage refuses the change. */
    fun setRemember(remember: Boolean)
}
