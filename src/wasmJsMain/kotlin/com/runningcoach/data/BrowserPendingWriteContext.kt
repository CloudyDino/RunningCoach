package com.runningcoach.data

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Allows a guarded in-flight write to update only the history belonging to its exact pending intent. */
internal class BrowserPendingWriteContext private constructor(
    val intent: String?,
    val scopedIntent: BrowserScopedWriteIntent?,
) : AbstractCoroutineContextElement(Key) {
    constructor(intent: String) : this(intent, null)

    constructor(intent: BrowserScopedWriteIntent) : this(null, intent)

    companion object Key : CoroutineContext.Key<BrowserPendingWriteContext>
}
