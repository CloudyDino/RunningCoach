package com.runningcoach.data

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Allows a guarded in-flight write to update only the history belonging to its exact pending intent. */
internal class BrowserPendingWriteContext(
    val intent: String,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BrowserPendingWriteContext>
}
