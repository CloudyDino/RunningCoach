package com.runningcoach.data

import kotlinx.serialization.json.Json

/**
 * Durable reservations for browser writes. A successful begin can outlive a cancelled caller; only a caller that has
 * established the remote outcome may finish it. A false result means the caller must review again, never send a write.
 */
internal class BrowserWriteJournal(
    databaseName: String,
    private val ownerId: String,
    private val records: BrowserRecordStore = BrowserRecordStore(databaseName),
) {
    init {
        require(ownerId.isNotBlank())
    }

    suspend fun pending(): List<BrowserScopedWriteIntent> = intents(checkedSnapshot())

    /**
     * As [pending], but a browser with no record lists nothing: every begin needs the record, so a browser that has
     * never saved anything has reserved nothing. Read in one transaction, so a record made meanwhile is not misread.
     */
    suspend fun pendingIfRecorded(): List<BrowserScopedWriteIntent> = checkedSnapshotOrNull()?.let(::intents).orEmpty()

    private fun intents(snapshot: BrowserRecordStore.Snapshot): List<BrowserScopedWriteIntent> {
        if (snapshot.pending != null) throw BrowserPendingWriteException()
        return snapshot.scoped.map {
            val intent = Json.decodeFromString(BrowserScopedWriteIntent.serializer(), it)
            require(intent.encode() == it) { "Browser write intent is not canonical" }
            intent
        }
    }

    suspend fun begin(intent: BrowserScopedWriteIntent): Boolean {
        val snapshot = checkedSnapshot()
        return records.beginScoped(snapshot.revision, intent)
    }

    suspend fun finish(intent: BrowserScopedWriteIntent): Boolean {
        val snapshot = checkedSnapshot()
        return records.finishScoped(snapshot.revision, intent)
    }

    suspend fun expand(
        previous: BrowserScopedWriteIntent,
        next: BrowserScopedWriteIntent,
    ): Boolean {
        val snapshot = checkedSnapshot()
        return records.expandScoped(snapshot.revision, previous, next)
    }

    private suspend fun checkedSnapshot(): BrowserRecordStore.Snapshot = checkedSnapshotOrNull() ?: throw BrowserPendingWriteException()

    /** The record, checked as this owner's, read in one transaction; null when this browser has none. */
    private suspend fun checkedSnapshotOrNull(): BrowserRecordStore.Snapshot? {
        val snapshot = records.load() ?: return null
        BrowserPreferencesCodec.decode(snapshot.payload, ownerId)
        return snapshot
    }
}
