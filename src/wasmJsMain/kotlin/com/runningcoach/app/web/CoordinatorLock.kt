package com.runningcoach.app

internal actual class CoordinatorLock {
    // wasmJs executes this non-suspending critical section on a single event loop.
    actual fun <T> withLock(block: () -> T): T = block()
}
