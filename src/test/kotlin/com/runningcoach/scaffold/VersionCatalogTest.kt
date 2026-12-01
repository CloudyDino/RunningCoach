package com.runningcoach.scaffold

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class VersionCatalogTest {
    private val catalog = VersionCatalog.load()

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
    fun `every catalog plugin declares a version from the catalog`() {
        assertTrue(catalog.plugins.isNotEmpty(), "No [plugins] parsed")
        catalog.plugins.values.forEach { plugin ->
            assertNotNull(plugin.coordinate, "Plugin ${plugin.alias} has no id")
            val version = catalog.resolvedVersion(plugin)
            assertTrue(!version.isNullOrBlank(), "Plugin ${plugin.alias} has no resolvable version (ref=${plugin.versionRef})")
        }
    }

    @Test
    fun `every catalog library has a catalog version or is managed by a catalog bom applied as a platform`() {
        assertTrue(catalog.libraries.isNotEmpty(), "No [libraries] parsed")
        val boms = catalog.libraries.values.filter { it.coordinate.orEmpty().endsWith("-bom") }
        val buildScript = RepoFiles.read("build.gradle.kts")

        catalog.libraries.values.forEach { lib ->
            val module = assertNotNull(lib.coordinate, "Library ${lib.alias} has no module")
            if (lib.versionRef != null || lib.version != null) {
                val version = catalog.resolvedVersion(lib)
                assertTrue(!version.isNullOrBlank(), "Library ${lib.alias} has unresolvable version.ref ${lib.versionRef}")
            } else {
                val group = module.substringBefore(':')
                val bom =
                    assertNotNull(
                        boms.firstOrNull { group.startsWith(it.coordinate!!.substringBefore(':')) },
                        "Versionless library ${lib.alias} ($module) is not covered by a catalog BOM",
                    )
                assertNotNull(catalog.resolvedVersion(bom), "BOM ${bom.alias} has no catalog version")
                val accessor = "platform(libs.${bom.alias.replace('-', '.')})"
                assertTrue(accessor in buildScript, "BOM ${bom.alias} must be applied via $accessor for ${lib.alias}")
            }
        }
    }

    @Test
    fun `kotlin gradle plugin version in the catalog has major version 2`() {
        val kotlinJvm =
            assertNotNull(
                catalog.plugins.values.firstOrNull { it.coordinate == "org.jetbrains.kotlin.jvm" },
                "Catalog has no org.jetbrains.kotlin.jvm plugin",
            )
        val version = assertNotNull(catalog.resolvedVersion(kotlinJvm), "Kotlin plugin version unresolved")
        assertEquals(2, version.substringBefore('.').toIntOrNull(), "Kotlin Gradle plugin version was $version")
        assertTrue(
            "alias(libs.plugins.${kotlinJvm.alias.replace('-', '.')})" in RepoFiles.read("build.gradle.kts"),
            "build.gradle.kts must apply the catalog's Kotlin JVM plugin",
        )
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
