package com.runningcoach.data

import kotlinx.coroutines.await
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.js.Promise
import kotlin.uuid.Uuid

/**
 * Atomic storage for one opaque record. A missing record is never replaced with defaults: callers must explicitly
 * establish that creating one is safe. A cancelled operation may still commit, so its outcome must be read back.
 */
internal class BrowserRecordStore(
    private val databaseName: String,
) {
    @Serializable
    data class Snapshot(
        val revision: String,
        val payload: String,
        val pending: String? = null,
    )

    suspend fun load(): Snapshot? = Json.decodeFromString<Snapshot?>(execute("read", "", "", ""))

    /** Creates the record only if it is still absent. */
    suspend fun create(payload: String): Boolean = execute("create", "", Uuid.random().toString(), payload) == "true"

    /** Replaces exactly the revision that was read; returns false if another writer changed or removed it. */
    suspend fun replace(
        revision: String,
        payload: String,
    ): Boolean = execute("replace", revision, Uuid.random().toString(), payload) == "true"

    /** Persists an intent before a remote write, only when this revision has no unresolved intent. */
    suspend fun beginPending(
        revision: String,
        intent: String,
    ): Boolean {
        require(intent.isNotBlank())
        return execute("begin", revision, Uuid.random().toString(), intent) == "true"
    }

    /** Clears only the exact intent already reconciled by the caller. */
    suspend fun finishPending(
        revision: String,
        intent: String,
    ): Boolean {
        require(intent.isNotBlank())
        return execute("finish", revision, Uuid.random().toString(), intent) == "true"
    }

    /** Updates safety history while retaining the exact active write intent. */
    suspend fun replacePending(
        revision: String,
        payload: String,
        intent: String,
    ): Boolean {
        require(intent.isNotBlank())
        return execute("replacePending", revision, Uuid.random().toString(), payload, intent) == "true"
    }

    private suspend fun execute(
        operation: String,
        expected: String,
        revision: String,
        payload: String,
        intent: String = "",
    ): String {
        val result =
            stringValue(storageOutcome(transact(databaseName, operation, expected, revision, payload, intent), STORAGE_FAILURE).await())
        if (result == STORAGE_FAILURE) throw BrowserStorageException()
        return result
    }

    private companion object {
        const val STORAGE_FAILURE = "__runningcoach_storage_failure__"
    }
}

internal class BrowserStorageException : Exception("Browser storage transaction failed")

private fun stringValue(value: JsString): String = js("value")

private fun storageOutcome(
    request: Promise<JsString>,
    failure: String,
): Promise<JsString> = js("request.catch(() => failure)")

private fun transact(
    name: String,
    operation: String,
    expected: String,
    revision: String,
    payload: String,
    intent: String,
): Promise<JsString> =
    js(
        """
        new Promise((resolve, reject) => {
            const request = indexedDB.open(name, 1);
            let blocked = false;
            request.onupgradeneeded = () => request.result.createObjectStore("records");
            request.onerror = () => reject(request.error);
            request.onblocked = () => {
                blocked = true;
                reject(new Error("Browser storage upgrade is blocked by another tab"));
            };
            request.onsuccess = () => {
                const db = request.result;
                if (blocked) {
                    db.close();
                    return;
                }
                db.onversionchange = () => db.close();
                let tx;
                try {
                    tx = db.transaction("records", operation === "read" ? "readonly" : "readwrite");
                    const records = tx.objectStore("records");
                    const read = records.get("preferences");
                    let result = "false";
                    let failure = null;
                    read.onsuccess = () => {
                        try {
                            const current = read.result;
                            if (current !== undefined) {
                                const basic = current !== null && typeof current === "object" &&
                                    typeof current.revision === "string" && current.revision &&
                                    typeof current.payload === "string";
                                const legacy = basic && current.version === 1 && Object.keys(current).length === 3;
                                const modern = basic && current.version === 2 && Object.keys(current).length === 4 &&
                                    (current.pending === null ||
                                     (typeof current.pending === "string" && current.pending.trim().length > 0));
                                if (!legacy && !modern) throw new Error("Browser safety record is corrupt");
                            }
                            const pending = current === undefined || current.version === 1 ? null : current.pending;
                            if (operation === "read") {
                                result = JSON.stringify(current === undefined ? null : {
                                    revision: current.revision, payload: current.payload, pending
                                });
                            } else if (operation === "create" && current === undefined) {
                                records.put({version: 2, revision, payload, pending: null}, "preferences");
                                result = "true";
                            } else if (operation === "replace" && current !== undefined &&
                                       current.revision === expected && pending === null) {
                                records.put({version: 2, revision, payload, pending: null}, "preferences");
                                result = "true";
                            } else if (operation === "begin" && current !== undefined &&
                                       current.revision === expected && pending === null) {
                                records.put({version: 2, revision, payload: current.payload, pending: payload}, "preferences");
                                result = "true";
                            } else if (operation === "finish" && current !== undefined &&
                                       current.revision === expected && pending === payload) {
                                records.put({version: 2, revision, payload: current.payload, pending: null}, "preferences");
                                result = "true";
                            } else if (operation === "replacePending" && current !== undefined &&
                                       current.revision === expected && pending === intent) {
                                records.put({version: 2, revision, payload, pending}, "preferences");
                                result = "true";
                            }
                        } catch (error) {
                            failure = error;
                            tx.abort();
                        }
                    };
                    tx.oncomplete = () => { db.close(); resolve(result); };
                    tx.onabort = () => {
                        db.close();
                        reject(failure || tx.error || new Error("Browser storage transaction was aborted"));
                    };
                } catch (error) {
                    db.close();
                    reject(error);
                }
            };
        })
        """,
    )
