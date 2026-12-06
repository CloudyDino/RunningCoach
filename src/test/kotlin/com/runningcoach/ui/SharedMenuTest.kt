package com.runningcoach.ui

import com.runningcoach.testing.RepoFiles
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals

class SharedMenuTest {
    @TempDir
    lateinit var dir: File

    private fun menus(repo: File = RepoFiles.root): Map<String, Int> =
        RepoFiles
            .kotlinSources(repo = repo)
            .associate { it.path to Regex("""\bDropdownMenu\(""").findAll(it.file.readText()).count() }
            .filterValues { it > 0 }

    @Test
    fun `§0f AC 100 every menu is the shared AppMenu, the one place a Material DropdownMenu is built`() {
        assertEquals(mapOf("ui/components/Inputs.kt" to 1), menus())
    }

    @Test
    fun `menu scan finds violations in common and web source sets`() {
        listOf("commonMain" to "Common", "wasmJsMain" to "Web").forEach { (set, name) ->
            File(dir, "src/$set/kotlin/com/runningcoach/ui/$name.kt").apply {
                parentFile.mkdirs()
                writeText("DropdownMenu()")
            }
        }
        assertEquals(mapOf("ui/Common.kt" to 1, "ui/Web.kt" to 1), menus(dir))
    }
}
