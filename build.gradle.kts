import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.ktlint)
}

version = libs.versions.app.get()

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(libs.compose.material3)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.java.keyring)

    testImplementation(kotlin("test"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
    // Scaffold tests read these repo files directly; declare them so edits re-run the tests.
    inputs
        .files(".gitignore", "README.md", "forge.config.json", "gradle/libs.versions.toml")
        .withPropertyName("scaffoldRepoFiles")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // Mirrors RepoFiles.gradleKtsFiles(), which scans every *.gradle.kts outside skipped dirs.
    inputs
        .files(
            fileTree(rootDir) {
                include("**/*.gradle.kts")
                exclude("**/.git/**", "**/.gradle/**", "**/.kotlin/**", "**/.idea/**", "**/.sdlc/**", "**/build/**", "**/out/**")
            },
        ).withPropertyName("scaffoldGradleScripts")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

compose.desktop {
    application {
        mainClass = "com.runningcoach.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "RunningCoach"
            packageVersion = version.toString()
            description = "Training plans and suggestions on top of intervals.icu."
            vendor = "CloudyDino"

            macOS {
                bundleID = "com.runningcoach.app"
                iconFile.set(project.file("icons/icon.icns"))
            }
            windows {
                iconFile.set(project.file("icons/icon.ico"))
            }
            linux {
                iconFile.set(project.file("icons/icon.png"))
            }
        }
    }
}

// Compose's iconFile reaches the .app bundle but not the separate packageDmg jpackage step, which otherwise gives the
// DMG volume jpackage's default icon (CMP-2042); pass --icon to that step directly.
tasks.withType<AbstractJPackageTask>().configureEach {
    if (targetFormat == TargetFormat.Dmg) {
        freeArgs.addAll("--icon", project.file("icons/icon.icns").absolutePath)
    }
}
