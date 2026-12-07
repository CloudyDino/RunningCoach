package com.runningcoach.app

internal actual class CoordinatorLock {
    private val lock = Any()

    actual fun <T> withLock(block: () -> T): T = synchronized(lock, block)
}
