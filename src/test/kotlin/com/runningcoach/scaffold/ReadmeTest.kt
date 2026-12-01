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
