package com.runningcoach.ui

import com.runningcoach.testing.RepoFiles
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The bundled fonts, subset by `scripts/subset-fonts.py`, against the text the app draws: every non-ASCII character in the
 * desktop's, the browser's, the shared and the preview's sources and text resources must be in each primary font or in
 * the browser's symbol fallbacks, so new text can't silently lose a glyph to the subsetting. Test sources are left out:
 * they hold deliberately odd strings (lone surrogates, emoji) the app never draws.
 */
class BrowserFontCoverageTest {
    @Test
    fun `bundled fonts cover non ASCII source and resource text`() {
        val commonFonts = RepoFiles.file("src/commonMain/composeResources/font").listFiles()!!.filter { it.extension == "ttf" }
        val fallbackFonts = RepoFiles.file("src/wasmJsMain/composeResources/font").listFiles()!!.filter { it.extension == "ttf" }
        check(commonFonts.isNotEmpty() && fallbackFonts.isNotEmpty())
        val fallback = fallbackFonts.map { Cmap(it.readBytes()) }
        val primary = commonFonts.associate { it.name to Cmap(it.readBytes()) }
        val roots =
            listOf(
                "src/commonMain/kotlin",
                "src/main/kotlin",
                "src/wasmJsMain/kotlin",
                "src/wasmJsPreview/kotlin",
                "src/commonMain/composeResources",
                "src/wasmJsMain/composeResources",
                "src/wasmJsMain/resources",
            )
        val textExtensions = setOf("kt", "xml", "json", "properties", "html", "svg")
        val missing = mutableSetOf<String>()
        roots
            .flatMap {
                RepoFiles
                    .file(it)
                    .walkTopDown()
                    .filter { f -> f.isFile && f.extension in textExtensions }
                    .toList()
            }.forEach { file ->
                val source =
                    Regex("""\\u([0-9a-fA-F]{4})""").replace(file.readText()) {
                        it.groupValues[1]
                            .toInt(16)
                            .toChar()
                            .toString()
                    }
                val text =
                    Regex("""&#(?:x([0-9a-fA-F]+)|([0-9]+));""").replace(source) {
                        val hex = it.groupValues[1]
                        val cp = if (hex.isNotEmpty()) hex.toInt(16) else it.groupValues[2].toInt()
                        String(Character.toChars(cp))
                    }
                val codepoints =
                    text
                        .codePoints()
                        .toArray()
                        .filter { it > 127 }
                        .toMutableSet()
                for (cp in codepoints) {
                    for ((name, cmap) in primary) {
                        if (!cmap.contains(cp) && fallback.none { it.contains(cp) }) {
                            missing.add(
                                "${file.relativeTo(RepoFiles.root)}: U+${cp.toString(16).uppercase()} missing from $name and fallbacks",
                            )
                        }
                    }
                }
            }
        assertTrue(missing.isEmpty(), missing.sorted().joinToString("\n"))
    }

    @Test
    fun `cmap reads present and missing glyphs`() {
        val roboto = Cmap(RepoFiles.file("src/commonMain/composeResources/font/roboto_regular.ttf").readBytes())
        val symbols = Cmap(RepoFiles.file("src/wasmJsMain/composeResources/font/mono_symbols.ttf").readBytes())
        assertTrue(roboto.contains('A'.code))
        assertFalse(roboto.contains(0x2192))
        assertTrue(symbols.contains(0x2192))
        assertFalse(symbols.contains(0x1F680))
    }
}

/** Reads Unicode cmap formats 4 and 12; glyph zero denotes a missing glyph. */
private class Cmap(
    bytes: ByteArray,
) {
    private val data = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)

    private fun u16(offset: Int) = data.getShort(offset).toInt() and 0xFFFF

    private fun u32(offset: Int) = data.getInt(offset).toLong() and 0xFFFFFFFFL

    private val tables: List<Int> =
        run {
            val directory = (0 until u16(4)).map { 12 + it * 16 }
            val cmap = directory.single { data.getInt(it) == 0x636D6170 }
            val start = u32(cmap + 8).toInt()
            (0 until u16(start + 2))
                .map { start + 4 + it * 8 }
                .filter { u16(it) == 0 || (u16(it) == 3 && u16(it + 2) in listOf(1, 10)) }
                .map { start + u32(it + 4).toInt() }
                .distinct()
                .filter { u16(it) == 4 || u16(it) == 12 }
                .also { check(it.isNotEmpty()) { "No Unicode cmap" } }
        }

    fun contains(cp: Int): Boolean = tables.any { if (u16(it) == 4) format4(it, cp) else format12(it, cp) }

    private fun format4(
        start: Int,
        cp: Int,
    ): Boolean {
        if (cp > 0xFFFF) return false
        val count = u16(start + 6) / 2
        val ends = start + 14
        val starts = ends + count * 2 + 2
        val deltas = starts + count * 2
        val ranges = deltas + count * 2
        for (i in 0 until count) {
            if (cp < u16(starts + i * 2) || cp > u16(ends + i * 2)) continue
            val delta = u16(deltas + i * 2)
            val range = u16(ranges + i * 2)
            val glyph =
                if (range == 0) {
                    (cp + delta) and 0xFFFF
                } else {
                    val value = u16(ranges + i * 2 + range + (cp - u16(starts + i * 2)) * 2)
                    if (value == 0) 0 else (value + delta) and 0xFFFF
                }
            return glyph != 0
        }
        return false
    }

    private fun format12(
        start: Int,
        cp: Int,
    ): Boolean {
        val count = u32(start + 12).toInt()
        for (i in 0 until count) {
            val group = start + 16 + i * 12
            val first = u32(group)
            val last = u32(group + 4)
            if (cp.toLong() in first..last) return u32(group + 8) + cp - first != 0L
        }
        return false
    }
}
