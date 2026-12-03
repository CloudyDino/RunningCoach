package com.runningcoach.ui

import com.runningcoach.testing.RepoFiles
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class SharedMenuTest {
    @Test
    fun `§0f AC 100 every menu is the shared AppMenu, the one place a Material DropdownMenu is built`() {
        val root = RepoFiles.file("src/main/kotlin/com/runningcoach")
        val menus =
            root
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .associate { it.relativeTo(root).invariantSeparatorsPath to Regex("""\bDropdownMenu\(""").findAll(it.readText()).count() }
                .filterValues { it > 0 }

        assertEquals(mapOf("ui/components/Inputs.kt" to 1), menus)
    }
}
