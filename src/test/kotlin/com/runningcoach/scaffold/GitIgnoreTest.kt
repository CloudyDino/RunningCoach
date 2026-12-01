package com.runningcoach.scaffold

import com.runningcoach.testing.RepoFiles
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Runs the committed `.gitignore` through `git check-ignore` inside an isolated temp repository. */
class GitIgnoreTest {
    @TempDir
    lateinit var tmp: File

    private val repo by lazy {
        File(tmp, "repo").also { dir ->
            dir.mkdirs()
            RepoFiles.file(".gitignore").copyTo(File(dir, ".gitignore"))
            assertEquals(0, git(dir, "init", "-q").exitCode, "git init failed")
        }
    }

    @Test
    fun `gitignore ignores gradle, build, idea, DS_Store and env paths`() {
        val paths = listOf(".gradle/", "build/", ".idea/", ".DS_Store", ".env")
        val result = git(repo, "check-ignore", *paths.toTypedArray())

        assertEquals(0, result.exitCode, "git check-ignore failed: ${result.output}")
        assertEquals(
            paths.toSet(),
            result.output
                .lines()
                .filter { it.isNotBlank() }
                .toSet(),
        )
    }

    @Test
    fun `gitignore does not ignore committed wrapper, build scripts, config or sources`() {
        val paths =
            listOf(
                "gradlew",
                "gradlew.bat",
                "gradle/wrapper/gradle-wrapper.jar",
                "gradle/wrapper/gradle-wrapper.properties",
                "gradle/libs.versions.toml",
                "build.gradle.kts",
                "settings.gradle.kts",
                "forge.config.json",
                ".editorconfig",
                "README.md",
                "src/main/kotlin/com/runningcoach/Main.kt",
                "src/test/kotlin/com/runningcoach/scaffold/GitIgnoreTest.kt",
            )
        val result = git(repo, "check-ignore", *paths.toTypedArray())

        // check-ignore exits 1 when none of the given paths is ignored.
        assertEquals(1, result.exitCode, "Unexpectedly ignored: ${result.output}")
        assertTrue(result.output.isBlank(), "Unexpectedly ignored: ${result.output}")
    }

    private data class GitResult(
        val exitCode: Int,
        val output: String,
    )

    private fun git(
        dir: File,
        vararg args: String,
    ): GitResult {
        val emptyConfig = File(tmp, "empty-gitconfig").apply { if (!exists()) writeText("") }
        val noExcludes = File(tmp, "no-global-excludes")
        val process =
            ProcessBuilder(listOf("git", "-c", "core.excludesFile=${noExcludes.path}") + args)
                .directory(dir)
                .redirectErrorStream(true)
                .apply {
                    environment()["GIT_CONFIG_GLOBAL"] = emptyConfig.path
                    environment()["GIT_CONFIG_NOSYSTEM"] = "1"
                }.start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS)) { "git ${args.joinToString(" ")} timed out" }
        return GitResult(process.exitValue(), output)
    }
}
