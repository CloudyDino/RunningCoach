package com.runningcoach.scaffold

import com.runningcoach.testing.RepoFiles
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReadmeTest {
    private val readme = RepoFiles.read("README.md")

    @Test
    fun `readme keeps the RunningCoach heading as its first line`() {
        assertEquals("# RunningCoach", readme.lineSequence().first { it.isNotBlank() }.trimEnd())
    }

    @ParameterizedTest
    @ValueSource(strings = ["Setup", "Build", "Run", "Test", "Packaging"])
    fun `readme has an instructions section`(section: String) {
        assertTrue(
            readme.lineSequence().any { it.trimEnd() == "## $section" },
            "README.md is missing a '## $section' section",
        )
    }

    @Test
    fun `move AC 140 readme describes Move to, drag and swap`() {
        val moving = readme.substringAfter("- **Moving workouts**:").substringBefore("\n- **")
        listOf("**Move to…**", "drag", "swaps").forEach { assertTrue(it in moving, "Moving workouts names $it: $moving") }
    }

    @Test
    fun `availability AC 134 readme describes Delete workout, and a replace is no longer the only deletion`() {
        val deleting = readme.substringAfter("- **Deleting workouts**:").substringBefore("\n- **")
        listOf("**Delete workout**", "can't be undone", "**Retry**").forEach {
            assertTrue(it in deleting, "Deleting workouts names $it: $deleting")
        }
        assertTrue("the only thing RunningCoach ever deletes" !in readme)
    }

    @Test
    fun `availability AC 134 readme says time off is added from the Calendar and written to intervals icu, and lists it in Settings`() {
        val timeOff = readme.substringAfter("- **Time off and training availability**:").substringBefore("\n- **")
        listOf("click a day", "drag across days", "written to intervals.icu", "edit or delete").forEach {
            assertTrue(it in timeOff, "Time off names $it: $timeOff")
        }
        assertTrue("- **Time off and injuries**:" in readme)
        assertTrue("never writes" !in readme && "Settings → Away periods" !in readme)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "./gradlew run",
            "./gradlew test",
            "./gradlew packageDmg",
            "./gradlew packageMsi",
            "./gradlew packageDeb",
        ],
    )
    fun `readme names the gradle command`(command: String) {
        assertTrue(Regex("""${Regex.escape(command)}(?![A-Za-z])""").containsMatchIn(readme), "README.md must name `$command`")
    }
}
