package com.runningcoach.data

import com.runningcoach.app.WriteReservations
import kotlinx.coroutines.await
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlin.js.Promise
import kotlin.uuid.Uuid

/**
 * Atomic storage for one opaque record. A missing record is never replaced with defaults: callers must explicitly
 * establish that creating one is safe. A cancelled operation may still commit, so its outcome must be read back.
 * Its compare-and-set writes are open so tests can commit another writer's change just before one.
 */
internal open class BrowserRecordStore(
    private val databaseName: String,
) {
    @Serializable
    data class Snapshot(
        val revision: String,
        val payload: String,
        val pending: String? = null,
        val scoped: List<String> = emptyList(),
    )

    suspend fun load(): Snapshot? = Json.decodeFromString<Snapshot?>(execute("read", "", "", ""))

    /** Creates the record only if it is still absent. */
    suspend fun create(payload: String): Boolean = execute("create", "", Uuid.random().toString(), payload) == "true"

    /** Replaces exactly the revision that was read; returns false if another writer changed or removed it. */
    open suspend fun replace(
        revision: String,
        payload: String,
    ): Boolean = execute("replace", revision, Uuid.random().toString(), payload) == "true"

    open suspend fun replaceIndependent(
        revision: String,
        payload: String,
        resources: Set<String>,
    ): Boolean {
        require(resources.isNotEmpty())
        resources.forEach { WriteReservations.conflicts(it, it) }
        return execute(
            "replaceIndependent",
            revision,
            Uuid.random().toString(),
            payload,
            Json.encodeToString(ListSerializer(String.serializer()), resources.sorted()),
        ) == "true"
    }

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

    /** Reserves all of an intent's resources atomically, unless any unresolved intent conflicts. */
    open suspend fun beginScoped(
        revision: String,
        intent: BrowserScopedWriteIntent,
    ): Boolean = execute("beginScoped", revision, Uuid.random().toString(), intent.encode()) == "true"

    /** Clears only the exact scoped intent that the caller has reconciled. */
    open suspend fun finishScoped(
        revision: String,
        intent: BrowserScopedWriteIntent,
    ): Boolean = execute("finishScoped", revision, Uuid.random().toString(), intent.encode()) == "true"

    /** Atomically expands an active reservation without dropping any of its existing resources. */
    open suspend fun expandScoped(
        revision: String,
        previous: BrowserScopedWriteIntent,
        next: BrowserScopedWriteIntent,
    ): Boolean {
        require(previous.id == next.id && previous.operation == next.operation)
        require(next.resources.containsAll(previous.resources))
        return execute("expandScoped", revision, Uuid.random().toString(), next.encode(), previous.encode()) == "true"
    }

    /** Replaces safety history while preserving every pending scoped intent. */
    open suspend fun replaceScoped(
        revision: String,
        payload: String,
        intent: BrowserScopedWriteIntent,
    ): Boolean = execute("replaceScoped", revision, Uuid.random().toString(), payload, intent.encode()) == "true"

    private suspend fun execute(
        operation: String,
        expected: String,
        revision: String,
        payload: String,
        intent: String = "",
    ): String {
        val result =
            stringValue(
                storageOutcome(
                    transact(databaseName, operation, expected, revision, payload, intent) { first, second ->
                        jsBoolean(WriteReservations.conflicts(first.toString(), second.toString()))
                    },
                    STORAGE_FAILURE,
                ).await(),
            )
        if (result == STORAGE_FAILURE) throw BrowserStorageException()
        return result
    }

    private companion object {
        const val STORAGE_FAILURE = "__runningcoach_storage_failure__"
    }
}

internal class BrowserStorageException : Exception("Browser storage transaction failed")

private fun stringValue(value: JsString): String = js("value")

private fun jsBoolean(value: Boolean): JsBoolean = js("value")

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
    resourceConflict: (JsString, JsString) -> JsBoolean,
): Promise<JsString> =
    js(
        """
        new Promise((resolve, reject) => {
            const request = indexedDB.open(name, 1);
            let blocked = false;
            let absentRead = false;
            request.onupgradeneeded = event => {
                if (operation === "read" && event.oldVersion === 0) {
                    absentRead = true;
                    request.transaction.abort();
                } else {
                    request.result.createObjectStore("records");
                }
            };
            request.onerror = () => absentRead ? resolve("null") : reject(request.error);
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
                            const validateIntent = raw => {
                                if (typeof raw !== "string" || !raw) throw new Error("Invalid scoped intent");
                                const value = JSON.parse(raw);
                                if (!value || typeof value !== "object" || Array.isArray(value) ||
                                    Object.keys(value).length !== 4 ||
                                    typeof value.id !== "string" || !value.id.trim() ||
                                    typeof value.operation !== "string" || !value.operation.trim() ||
                                    typeof value.details !== "string" || !value.details.trim() ||
                                    !Array.isArray(value.resources) || !value.resources.length ||
                                    value.resources.some(x => typeof x !== "string" || !x.trim()) ||
                                    new Set(value.resources).size !== value.resources.length) {
                                    throw new Error("Invalid scoped intent");
                                }
                                value.resources.forEach(resource => resourceConflict(resource, resource));
                                return value;
                            };
                            const conflicts = (a, b) =>
                                a.some(first => b.some(second => resourceConflict(first, second)));
                            if (current !== undefined) {
                                const basic = current !== null && typeof current === "object" &&
                                    typeof current.revision === "string" && current.revision &&
                                    typeof current.payload === "string";
                                const legacy = basic && current.version === 1 && Object.keys(current).length === 3;
                                const modern = basic && current.version === 2 && Object.keys(current).length === 4 &&
                                    (current.pending === null ||
                                     (typeof current.pending === "string" && current.pending.trim().length > 0));
                                const scoped = basic && current.version === 3 && Object.keys(current).length === 5 &&
                                    (current.pending === null ||
                                     (typeof current.pending === "string" && current.pending.trim().length > 0)) &&
                                    Array.isArray(current.scoped);
                                if (!legacy && !modern && !scoped) throw new Error("Browser safety record is corrupt");
                                if (scoped) {
                                    const intents = current.scoped.map(validateIntent);
                                    if (current.pending !== null && intents.length) throw new Error("Conflicting safety records");
                                    for (let i = 0; i < intents.length; i++) {
                                        for (let j = 0; j < i; j++) {
                                            if (intents[i].id === intents[j].id ||
                                                conflicts(intents[i].resources, intents[j].resources)) {
                                                throw new Error("Conflicting scoped intents");
                                            }
                                        }
                                    }
                                }
                            }
                            const pending = current === undefined || current.version === 1 ? null : current.pending;
                            const scoped = current === undefined || current.version !== 3 ? [] : current.scoped;
                            if (operation === "read") {
                                result = JSON.stringify(current === undefined ? null : {
                                    revision: current.revision, payload: current.payload, pending, scoped
                                });
                            } else if (operation === "create" && current === undefined) {
                                records.put({version: 2, revision, payload, pending: null}, "preferences");
                                result = "true";
                            } else if (operation === "replace" && current !== undefined &&
                                       current.revision === expected && pending === null && scoped.length === 0) {
                                records.put({version: 2, revision, payload, pending: null}, "preferences");
                                result = "true";
                            } else if (operation === "replaceIndependent" && current !== undefined &&
                                       current.revision === expected && pending === null) {
                                const targets = JSON.parse(intent);
                                if (!Array.isArray(targets) || !targets.length ||
                                    targets.some(target => typeof target !== "string" || !target.trim())) {
                                    throw new Error("Invalid preference update resources");
                                }
                                targets.forEach(target => resourceConflict(target, target));
                                if (!scoped.map(validateIntent).some(existing => conflicts(existing.resources, targets))) {
                                    records.put({version: 3, revision, payload, pending: null, scoped}, "preferences");
                                    result = "true";
                                }
                            } else if (operation === "begin" && current !== undefined &&
                                       current.revision === expected && pending === null && scoped.length === 0) {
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
                            } else if (operation === "beginScoped" && current !== undefined &&
                                       current.revision === expected && pending === null) {
                                const next = validateIntent(payload);
                                if (!scoped.map(validateIntent).some(existing =>
                                    existing.id === next.id || conflicts(existing.resources, next.resources))) {
                                    records.put({version: 3, revision, payload: current.payload, pending: null,
                                                 scoped: [...scoped, payload]}, "preferences");
                                    result = "true";
                                }
                            } else if (operation === "finishScoped" && current !== undefined &&
                                       current.revision === expected && pending === null && scoped.includes(payload)) {
                                records.put({version: 3, revision, payload: current.payload, pending: null,
                                             scoped: scoped.filter(item => item !== payload)}, "preferences");
                                result = "true";
                            } else if (operation === "expandScoped" && current !== undefined &&
                                       current.revision === expected && pending === null && scoped.includes(intent)) {
                                const previous = validateIntent(intent);
                                const next = validateIntent(payload);
                                if (previous.id !== next.id || previous.operation !== next.operation ||
                                    previous.resources.some(resource => !next.resources.includes(resource))) {
                                    throw new Error("Cannot replace or shrink a scoped intent");
                                }
                                if (!scoped.filter(item => item !== intent).map(validateIntent).some(existing =>
                                    existing.id === next.id || conflicts(existing.resources, next.resources))) {
                                    records.put({version: 3, revision, payload: current.payload, pending: null,
                                                 scoped: scoped.map(item => item === intent ? payload : item)}, "preferences");
                                    result = "true";
                                }
                            } else if (operation === "replaceScoped" && current !== undefined &&
                                       current.revision === expected && pending === null && scoped.includes(intent)) {
                                records.put({version: 3, revision, payload, pending: null, scoped}, "preferences");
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
