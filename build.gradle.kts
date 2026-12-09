import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.ktlint)
}

version = libs.versions.app.get()

kotlin {
    jvmToolchain(21)
    jvm("desktop")
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        nodejs()
        browser {
            testTask {
                enabled = providers.gradleProperty("enableBrowserTests").map { it.toBoolean() }.getOrElse(false)
                useKarma {
                    useChromeHeadless()
                }
            }
        }
        binaries.executable()
        // The development-only UI preview is its own executable, so the app's Wasm distribution never contains it.
        val main = compilations.getByName("main")
        binaries.executable(compilations.create("preview") { associateWith(main) })
    }

    sourceSets {
        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.ui)
            implementation(compose.components.resources)
            implementation(libs.compose.material3)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.datetime)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlincrypto.hash.sha2)
            implementation(libs.ktor.client.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        getByName("wasmJsMain") {
            dependencies {
                implementation(libs.kotlincrypto.hash.md)
                implementation(
                    npm(
                        "@js-joda/core",
                        libs.versions.js.joda.core
                            .get(),
                    ),
                )
                implementation(
                    npm(
                        "@js-joda/timezone",
                        libs.versions.js.joda.timezone
                            .get(),
                    ),
                )
            }
        }
        getByName("wasmJsTest") {
            dependencies {
                implementation(
                    npm(
                        "fake-indexeddb",
                        libs.versions.fake.indexeddb
                            .get(),
                    ),
                )
            }
        }
        getByName("desktopMain") {
            // Added, not set: the Compose resources plugin registers its generated sources here too.
            kotlin.srcDir("src/main/kotlin")
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation(libs.kotlinx.coroutines.swing)
                implementation(libs.ktor.client.cio)
                implementation(libs.ktor.client.content.negotiation)
                implementation(libs.ktor.serialization.kotlinx.json)
                implementation(libs.java.keyring)
            }
        }
        getByName("desktopTest") {
            kotlin.setSrcDirs(listOf("src/test/kotlin"))
            resources.setSrcDirs(listOf("src/test/resources"))
            dependencies {
                implementation(project.dependencies.platform(libs.junit.bom))
                implementation(libs.junit.jupiter)
                runtimeOnly(libs.junit.platform.launcher)
                implementation(libs.ktor.client.mock)
                implementation(compose.desktop.uiTestJUnit4)
            }
        }
    }
}

tasks.named<Copy>("wasmJsProcessResources") {
    from("site") {
        include("privacy.html", "style.css", "favicon.svg")
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Scaffold tests read these repo files directly; declare them so edits re-run the tests.
    inputs
        .files(".gitignore", "README.md", "forge.config.json", "gradle/libs.versions.toml")
        .withPropertyName("scaffoldRepoFiles")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .files(
            fileTree("src/commonMain"),
            fileTree("src/wasmJsMain"),
        ).withPropertyName("browserFontCoverageSources")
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

// The development-only UI preview, served as plain ES modules without webpack: its optimized module, Skiko, the app's
// Compose resources and js-joda's ES module, which preview.html maps the bare `@js-joda/core` import to.
val wasmJsPreviewDistribution by tasks.registering(Sync::class) {
    group = "kotlin browser"
    description = "Assembles the development-only UI preview in build/dist/wasmJs/preview; never part of a release."
    val optimize = tasks.named("compilePreviewProductionExecutableKotlinWasmJsOptimize")
    from(optimize.map { it.outputs.files.filter { dir -> dir.name == "optimized" } }) { exclude("*.map") }
    from(tasks.named("unpackPreviewSkikoRuntimeForWasmJs"))
    from(tasks.named("wasmJsProcessResources")) { exclude("index.html") }
    from(tasks.named("wasmJsPreviewProcessResources"))
    from(rootProject.layout.buildDirectory.file("wasm/node_modules/@js-joda/core/dist/js-joda.esm.js")) {
        rename { "js-joda-core.mjs" }
    }
    dependsOn(rootProject.tasks.named("kotlinWasmNpmInstall"))
    into(layout.buildDirectory.dir("dist/wasmJs/preview"))
}

// Compile the preview in every build, so it keeps up with the shared UI it shows.
tasks.named("check") { dependsOn("compilePreviewKotlinWasmJs") }

// commonMain uses Compose, so the Node test binary links Skiko, whose loader is browser-only; preload the shim it needs.
tasks.named<org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest>("wasmJsNodeTest") {
    val shim = file("src/wasmJsTest/node/skiko-node-shim.mjs")
    inputs.file(shim).withPropertyName("skikoNodeShim").withPathSensitivity(PathSensitivity.RELATIVE)
    environment("NODE_OPTIONS", "--import=${shim.toURI()}")
}

tasks.register<Test>("test") {
    group = "verification"
    description = "Runs the desktop test suite."
    val desktopTest = tasks.getByName<Test>("desktopTest")
    testClassesDirs = desktopTest.testClassesDirs
    classpath = desktopTest.classpath
    dependsOn("desktopTestClasses")
}

tasks.register<JavaExec>("readinessReport") {
    group = "verification"
    description = "Writes build/reports/readiness-report.txt: example runners' plans and readiness notes."
    val desktopTest = tasks.getByName<Test>("desktopTest")
    classpath = desktopTest.classpath
    mainClass = "com.runningcoach.tools.ReadinessReportKt"
    workingDir = rootDir
    dependsOn("desktopTestClasses")
}

compose.resources {
    packageOfResClass = "com.runningcoach.resources"
}

compose.desktop {
    application {
        mainClass = "com.runningcoach.MainKt"

        // Extra ProGuard rules for the release build, on top of Compose's defaults (see the file for why).
        buildTypes.release.proguard {
            configurationFiles.from(project.file("proguard-rules.pro"))
        }

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "RunningCoach"
            packageVersion = version.toString()
            description = "Training plans and suggestions on top of intervals.icu."
            vendor = "CloudyDino"

            // jlink bundles only these modules into the packaged runtime. The first four come from
            // `./gradlew suggestRuntimeModules`; jdk.crypto.ec supplies the EC/ECDHE algorithms Ktor's TLS needs for
            // HTTPS (looked up by name, so jdeps can't see it), and java.naming backs the JDK's TLS certificate code.
            modules("java.instrument", "java.management", "jdk.security.auth", "jdk.unsupported", "jdk.crypto.ec", "java.naming")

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

// jpackage also leaves the .dmg file itself (as Finder shows it before mounting) with a generic icon; set it with
// NSWorkspace.setIcon after each DMG build. Skipped, not failed, when swift (Xcode command-line tools) is missing.
listOf("packageDmg" to "main", "packageReleaseDmg" to "main-release").forEach { (packageTask, variant) ->
    val fixTask =
        tasks.register<Exec>("${packageTask}FileIcon") {
            group = "compose desktop"
            description = "Sets the RunningCoach icon on the .dmg produced by $packageTask."
            val dmg = layout.buildDirectory.file("compose/binaries/$variant/dmg/RunningCoach-$version.dmg")
            val icon = file("icons/icon.icns")
            val script = file("scripts/set-file-icon.swift")
            inputs.files(icon, script)
            commandLine(
                "sh",
                "-c",
                """command -v swift >/dev/null || { echo "swift not found; .dmg file icon not set" >&2; exit 0; }; swift "$0" "$1" "$2"""",
                script.absolutePath,
                icon.absolutePath,
                dmg.get().asFile.absolutePath,
            )
        }
    tasks.matching { it.name == packageTask }.configureEach { finalizedBy(fixTask) }
}

// One-step local install on macOS: builds the release (ProGuard) .app and copies it into /Applications.
tasks.register<Exec>("installReleaseApp") {
    group = "compose desktop"
    description = "Builds the release RunningCoach.app and installs it into /Applications (or ~/Applications)."
    dependsOn("createReleaseDistributable")
    onlyIf { System.getProperty("os.name").startsWith("Mac") }
    commandLine(
        "bash",
        file("scripts/install-macos.sh").absolutePath,
        layout.buildDirectory
            .dir("compose/binaries/main-release/app/RunningCoach.app")
            .get()
            .asFile.absolutePath,
    )
}

// Tests that need a second real document fail without a browser, so Node skips them; Chrome runs them when
// -PenableBrowserTests=true enables wasmJsBrowserTest.
tasks.named<org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest>("wasmJsNodeTest") {
    filter.excludeTestsMatching("com.runningcoach.testing.BrowserOnly*")
}

// The Compose resources plugin adds its generated Res accessors to the source sets; only hand-written code is linted.
tasks.withType<org.jlleitschuh.gradle.ktlint.tasks.BaseKtLintCheckTask>().configureEach {
    val generated =
        layout.buildDirectory
            .dir("generated")
            .get()
            .asFile
    exclude { it.file.startsWith(generated) }
}
