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
    )

    suspend fun load(): Snapshot? = Json.decodeFromString<Snapshot?>(execute("read", "", "", ""))

    /** Creates the record only if it is still absent. */
    suspend fun create(payload: String): Boolean = execute("create", "", Uuid.random().toString(), payload) == "true"

    /** Replaces exactly the revision that was read; returns false if another writer changed or removed it. */
    suspend fun replace(
        revision: String,
        payload: String,
    ): Boolean = execute("replace", revision, Uuid.random().toString(), payload) == "true"

    private suspend fun execute(
        operation: String,
        expected: String,
        revision: String,
        payload: String,
    ): String {
        val result = stringValue(storageOutcome(transact(databaseName, operation, expected, revision, payload), STORAGE_FAILURE).await())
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
                            if (current !== undefined &&
                                (current === null || typeof current !== "object" || current.version !== 1 ||
                                 typeof current.revision !== "string" || !current.revision ||
                                 typeof current.payload !== "string" || Object.keys(current).length !== 3)) {
                                throw new Error("Browser safety record is corrupt");
                            }
                            if (operation === "read") {
                                result = JSON.stringify(current === undefined ? null : {
                                    revision: current.revision, payload: current.payload
                                });
                            } else if ((operation === "create" && current === undefined) ||
                                       (operation === "replace" && current !== undefined && current.revision === expected)) {
                                records.put({version: 1, revision, payload}, "preferences");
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
