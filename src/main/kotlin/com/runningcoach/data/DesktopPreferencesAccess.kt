package com.runningcoach.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

internal class DesktopPreferencesAccess(
    private val store: PreferencesStore,
    private val dispatcher: CoroutineDispatcher,
) : PreferencesAccess {
    override suspend fun load(): AppPreferences = withContext(dispatcher) { store.load() }

    override suspend fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences =
        withContext(dispatcher) { store.update(transform) }
}
