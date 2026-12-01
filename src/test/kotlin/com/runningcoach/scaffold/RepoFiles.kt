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

/** Minimal reader for the subset of TOML used by `gradle/libs.versions.toml`. */
class VersionCatalog(
    text: String,
) {
    data class Entry(
        val alias: String,
        val coordinate: String?,
        val versionRef: String?,
        val version: String?,
    )

    val versions: Map<String, String>
    val libraries: Map<String, Entry>
    val plugins: Map<String, Entry>

    init {
        val sections = mutableMapOf<String, MutableMap<String, String>>()
        var current: MutableMap<String, String>? = null
        text.lineSequence().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.forEach { line ->
            val header = SECTION.matchEntire(line)
            if (header != null) {
                current = sections.getOrPut(header.groupValues[1]) { linkedMapOf() }
            } else {
                val kv = checkNotNull(KEY_VALUE.matchEntire(line)) { "Unparseable catalog line: $line" }
                checkNotNull(current) { "Entry outside a section: $line" }[kv.groupValues[1]] = kv.groupValues[2].trim()
            }
        }
        versions = sections["versions"].orEmpty().mapValues { (_, raw) -> raw.trim('"') }
        libraries = sections["libraries"].orEmpty().mapValues { (alias, raw) -> entry(alias, raw, "module") }
        plugins = sections["plugins"].orEmpty().mapValues { (alias, raw) -> entry(alias, raw, "id") }
    }

    /** The concrete version string of [entry], following `version.ref` into `[versions]`. */
    fun resolvedVersion(entry: Entry): String? = entry.version ?: entry.versionRef?.let { versions[it] }

    private fun entry(
        alias: String,
        raw: String,
        coordinateKey: String,
    ): Entry =
        Entry(
            alias = alias,
            coordinate = attr(raw, coordinateKey),
            versionRef = attr(raw, "version.ref"),
            version = attr(raw, "version"),
        )

    private fun attr(
        raw: String,
        key: String,
    ): String? = Regex("""(?:^|[{,\s])${Regex.escape(key)}\s*=\s*"([^"]*)"""").find(raw)?.groupValues?.get(1)

    companion object {
        private val SECTION = Regex("""^\[([A-Za-z0-9_-]+)]$""")
        private val KEY_VALUE = Regex("""^([A-Za-z0-9_.-]+)\s*=\s*(.+)$""")

        fun load(): VersionCatalog = VersionCatalog(RepoFiles.read("gradle/libs.versions.toml"))
    }
}
