package com.runningcoach.scaffold

import com.runningcoach.data.AppInfo
import com.runningcoach.testing.RepoFiles
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class VersionCatalogTest {
    @Test
    fun `no gradle kts file contains a literal dependency or plugin version`() {
        val files = RepoFiles.gradleKtsFiles()
        val names = files.map { it.relativeTo(RepoFiles.root).path }
        assertTrue("build.gradle.kts" in names && "settings.gradle.kts" in names, "Scan found only $names")

        val offenders =
            files.flatMap { file ->
                file.readLines().mapIndexedNotNull { i, line ->
                    if (containsLiteralVersion(line)) "${file.relativeTo(RepoFiles.root).path}:${i + 1}: ${line.trim()}" else null
                }
            }
        assertEquals(emptyList(), offenders, "Versions must come from gradle/libs.versions.toml")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """    implementation("io.ktor:ktor-client-core:3.6.2")""",
            """    testImplementation("org.junit.jupiter:junit-jupiter:5.14.5")""",
            """    id("org.jetbrains.kotlin.jvm") version "2.4.10"""",
            """    kotlin("jvm") version "2.4.10-RC2"""",
            """    implementation(group = "com.github.javakeyring", name = "java-keyring", version = "1.0.4")""",
            """    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:latest.release")""",
        ],
    )
    fun `literal version scan flags a hard-coded version`(line: String) {
        assertTrue(containsLiteralVersion(line), "Scanner missed literal version in: $line")
    }

    @Test
    fun `kotlin gradle plugin version in the catalog has major version 2`() {
        val catalog = RepoFiles.read("gradle/libs.versions.toml")
        val ref =
            assertNotNull(
                Regex("""(?m)^\S+\s*=\s*\{[^}]*id\s*=\s*"org\.jetbrains\.kotlin\.multiplatform"[^}]*version\.ref\s*=\s*"([^"]+)"""")
                    .find(catalog),
                "Catalog has no org.jetbrains.kotlin.multiplatform plugin with a version.ref",
            ).groupValues[1]
        val version =
            assertNotNull(
                Regex("""(?m)^${Regex.escape(ref)}\s*=\s*"([^"]+)"""").find(catalog),
                "Catalog has no [versions] entry '$ref'",
            ).groupValues[1]
        assertEquals(2, version.substringBefore('.').toIntOrNull(), "Kotlin Gradle plugin version was $version")
    }

    @Test
    fun `the app version in the catalog is the version sent in the User-Agent`() {
        val catalog = RepoFiles.read("gradle/libs.versions.toml")
        val version =
            assertNotNull(Regex("""(?m)^app\s*=\s*"([^"]+)"""").find(catalog), "Catalog has no [versions] entry 'app'").groupValues[1]
        assertEquals(version, AppInfo.VERSION)
    }

    @Test
    fun `java-keyring is pinned exactly with a comment explaining the not-found message dependency`() {
        val lines = RepoFiles.read("gradle/libs.versions.toml").lines()
        val pin = lines.indexOf("""java-keyring = "1.0.4"""")
        assertTrue(pin > 0, "Catalog has no exact java-keyring = \"1.0.4\" entry")
        val comment = lines[pin - 1].trim()
        assertTrue(comment.startsWith("#") && "not-found" in comment, "Line above the java-keyring pin was: $comment")
    }

    private companion object {
        private val DOTTED_VERSION = Regex(""""\d+\.\d+[^"]*"""")
        private val GAV_COORDINATE = Regex(""""[\w.-]+:[\w.-]+:[^"]+"""")
        private val VERSION_ARGUMENT = Regex("""\bversion\s*(=|\(|\s)\s*"""")

        fun containsLiteralVersion(line: String): Boolean {
            val code = line.substringBefore("//")
            return DOTTED_VERSION.containsMatchIn(code) || GAV_COORDINATE.containsMatchIn(code) || VERSION_ARGUMENT.containsMatchIn(code)
        }
    }
}
