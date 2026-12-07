package com.runningcoach

import com.runningcoach.data.PreferencesStore
import com.runningcoach.testing.InMemorySecretStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertTrue

/**
 * The desktop's own services: calendar workout edits are on there, since they are off unless a platform turns them on
 * (DOMAIN "Moving and deleting calendar workouts"), so the feature cannot silently go from the desktop.
 */
class DesktopServicesTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `the desktop turns calendar workout edits on`() {
        val services = desktopServices(InMemorySecretStore(), PreferencesStore(dir.resolve("preferences.json")))

        assertTrue(services.calendarWorkoutEdits)
    }
}
