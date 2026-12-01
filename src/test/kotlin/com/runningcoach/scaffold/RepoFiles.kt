package com.runningcoach.scaffold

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
}
