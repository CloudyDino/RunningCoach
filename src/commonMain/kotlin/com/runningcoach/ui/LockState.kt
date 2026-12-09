package com.runningcoach.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.flow.StateFlow

/** One reason the session may be locked: [flow]'s value [locks] it, and may say why ([hint]). */
class LockSource<T>(
    private val flow: StateFlow<T>,
    private val locks: (T) -> Boolean,
    private val hint: (T) -> String? = { null },
) {
    internal fun lockedNow(): Boolean = locks(flow.value)

    internal fun hintNow(): String? = hint(flow.value).takeIf { lockedNow() }

    @Composable
    internal fun collected(): Pair<Boolean, String?> {
        val value = flow.collectAsState().value
        return locks(value) to hint(value).takeIf { locks(value) }
    }
}

/**
 * Whether a write, a recovery check or a setup step is running for the session, so the controls that would change what
 * it applies to, or start another, wait: one lock from every [sources], read the same way by each screen.
 */
class LockState(
    private val sources: List<LockSource<*>>,
) {
    /** Locked now, for a callback deciding whether to act. */
    fun isLocked(): Boolean = sources.any { it.lockedNow() }

    /** Why it is locked now, when a source says. */
    fun hint(): String? = sources.firstNotNullOfOrNull { it.hintNow() }

    /** Locked, as the composition reads it; every source is read each time, so the composition's shape never changes. */
    @Composable
    fun locked(): Boolean = sources.map { it.collected().first }.any { it }

    /** Why it is locked, as the composition reads it. */
    @Composable
    fun lockHint(): String? = sources.map { it.collected().second }.firstNotNullOfOrNull { it }
}
