package com.runningcoach.app

import com.runningcoach.data.AppPreferences
import com.runningcoach.data.PreferencesAccess
import com.runningcoach.data.PreferencesAccessException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class PreferencesServicesTest {
    private val services =
        object : PreferencesServices {
            override val preferences =
                object : PreferencesAccess {
                    override suspend fun load(): AppPreferences = throw PreferencesAccessException("Safety history is missing")

                    override suspend fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences = error("not used")
                }
        }

    @Test
    fun safetyFailureKeepsItsMessage() =
        runTest {
            val failure = assertFailsWith<PreferencesException> { services.preferencesIo("read") { it.load() } }
            assertEquals("Safety history is missing", failure.message)
        }

    @Test
    fun serializationFailureKeepsTheDesktopMessage() =
        runTest {
            val failure =
                assertFailsWith<PreferencesException> { services.preferencesIo("read") { throw SerializationException("bad data") } }
            assertEquals("Could not read the preferences file: bad data", failure.message)
        }

    @Test
    fun cancellationAndProgrammingErrorsPropagate() =
        runTest {
            val cancelled = CancellationException("cancelled")
            val bug = IllegalStateException("bug")
            assertSame(cancelled, assertFailsWith<CancellationException> { services.preferencesIo("read") { throw cancelled } })
            assertSame(bug, assertFailsWith<IllegalStateException> { services.preferencesIo("read") { throw bug } })
        }
}
