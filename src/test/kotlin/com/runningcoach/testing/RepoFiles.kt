package com.runningcoach.testing

import java.io.File

/** Locates and reads files of this repository's working tree (not its git history). */
object RepoFiles {
    private val skippedDirs = setOf(".git", ".gradle", ".kotlin", ".idea", ".sdlc", "build", "out")

    val root: File by lazy {
        generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "settings.gradle.kts").isFile }
            ?: error("settings.gradle.kts not found above ${System.getProperty("user.dir")}")
    }

    fun file(relativePath: String): File = File(root, relativePath)

    fun read(relativePath: String): String {
        val f = file(relativePath)
        check(f.isFile) { "Expected repo file $relativePath at ${f.path}" }
        return f.readText()
    }

    fun gradleKtsFiles(): List<File> =
        root
            .walkTopDown()
            .onEnter { it == root || it.name !in skippedDirs }
            .filter { it.isFile && it.name.endsWith(".gradle.kts") }
            .toList()

    data class KotlinSource(
        val file: File,
        val path: String,
    )

    /** Kotlin files in all project source sets; paths are relative to the application package when applicable. */
    fun kotlinSources(
        tests: Boolean = false,
        repo: File = root,
    ): List<KotlinSource> {
        val roots =
            repo
                .walkTopDown()
                .onEnter { it == repo || it.name !in skippedDirs }
                .filter { it.isDirectory && it.name == "kotlin" && it.parentFile?.parentFile?.name == "src" }
                .filter { it.parentFile.name.contains("test", ignoreCase = true) == tests }
                .toList()
        val files =
            roots.flatMap { sourceRoot ->
                sourceRoot
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "kt" }
                    .map { KotlinSource(it, it.relativeTo(sourceRoot).invariantSeparatorsPath.removePrefix("com/runningcoach/")) }
                    .toList()
            }
        check(files.map { it.path }.toSet().size == files.size) { "Duplicate Kotlin paths across source sets" }
        return files
    }
}
