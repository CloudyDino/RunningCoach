package com.runningcoach.scaffold

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Static check that the build registers `packageDmg`/`packageMsi`/`packageDeb`: the Compose plugin creates
 * `package<Format>` for each entry of `nativeDistributions.targetFormats`. The live `./gradlew tasks --all`
 * listing is a VERIFY command check.
 */
class PackagingConfigTest {
    private val buildScript = RepoFiles.read("build.gradle.kts")

    @Test
    fun `build applies the compose multiplatform plugin from the catalog`() {
        val compose =
            assertNotNull(
                VersionCatalog
                    .load()
                    .plugins.values
                    .firstOrNull { it.coordinate == "org.jetbrains.compose" },
                "Catalog has no org.jetbrains.compose plugin",
            )
        assertTrue("alias(libs.plugins.${compose.alias.replace('-', '.')})" in buildScript)
    }

    @Test
    fun `native distributions target dmg, msi and deb`() {
        val call =
            assertNotNull(
                Regex("""targetFormats\(([^)]*)\)""").find(buildScript),
                "build.gradle.kts has no nativeDistributions targetFormats(...)",
            )
        val formats = Regex("""TargetFormat\.(\w+)""").findAll(call.groupValues[1]).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("Dmg", "Msi", "Deb"), formats)
    }
}
