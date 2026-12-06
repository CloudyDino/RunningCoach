package com.runningcoach.testing

import com.runningcoach.data.SecretStore
import com.runningcoach.data.SecretStoreException

/** [SecretStore] fake; the fail flags simulate an unavailable OS secret store. */
class InMemorySecretStore(
    var failOnWrite: Boolean = false,
    var failOnRead: Boolean = false,
    var failOnDelete: Boolean = false,
) : SecretStore {
    val entries = mutableMapOf<String, String>()

    override val locationLabel = "memory"

    override fun read(account: String): String? {
        if (failOnRead) throw SecretStoreException("OS secret store unavailable: simulated read failure", null)
        return entries[account]
    }

    override fun write(
        account: String,
        secret: String,
    ) {
        if (failOnWrite) throw SecretStoreException("OS secret store unavailable: simulated write failure", null)
        entries[account] = secret
    }

    override fun delete(account: String) {
        if (failOnDelete) throw SecretStoreException("OS secret store unavailable: simulated delete failure", null)
        entries.remove(account)
    }
}
