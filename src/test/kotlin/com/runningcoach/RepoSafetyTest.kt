package com.runningcoach

import com.runningcoach.data.IntervalsClient
import com.runningcoach.scaffold.RepoFiles
import io.ktor.client.engine.HttpClientEngine
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Guards that tests can never reach the live intervals.icu API. */
class RepoSafetyTest {
    // Assembled from fragments so this file's own source never matches.
    private val engines = listOf("C" + "IO", "Ok" + "Http", "Apa" + "che5?", "Dar" + "win", "Ja" + "va")
    private val enginePackage = Regex("""io\.ktor\.client\.engine\.""" + "(cio|okhttp|java|apache5?|darwin)" + """\b""")
    private val engineFactory =
        Regex(
            """\b(""" + engines.joinToString("|") + """)\s*\.\s*(create|config)\b|""" +
                """HttpClient\s*\(\s*(""" + engines.joinToString("|") + """)\b""",
        )

    @Test
    fun `no test source references a real Ktor engine`() {
        val sources =
            RepoFiles
                .file("src/test/kotlin")
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .toList()
        assertTrue(sources.any { it.name == "RepoSafetyTest.kt" }, "scan did not reach the test sources")

        val offenders =
            sources.flatMap { file ->
                file.readLines().mapIndexedNotNull { index, line ->
                    val hit = enginePackage.containsMatchIn(line) || engineFactory.containsMatchIn(line)
                    if (hit) "${file.relativeTo(RepoFiles.root)}:${index + 1}: ${line.trim()}" else null
                }
            }
        assertTrue(offenders.isEmpty(), "Real Ktor engine referenced in tests:\n${offenders.joinToString("\n")}")
    }

    @Test
    fun `the engine patterns catch real engine usage`() {
        val engineImport = "import io.ktor.client.engine." + "cio." + "C" + "IO"
        val factoryCalls =
            listOf(
                "C" + "IO.create()",
                "HttpClient(" + "Ok" + "Http)",
                "Dar" + "win.create { }",
                "HttpClient(" + "Ja" + "va) {",
            )

        assertTrue(enginePackage.containsMatchIn(engineImport), engineImport)
        factoryCalls.forEach { assertTrue(engineFactory.containsMatchIn(it), it) }
        assertFalse(engineFactory.containsMatchIn("HttpClient(engine)"), "MockEngine-backed construction must pass")
    }

    @Test
    fun `every IntervalsClient constructor requires an explicit engine and has no default arguments`() {
        val constructors = IntervalsClient::class.java.declaredConstructors
        assertTrue(constructors.isNotEmpty())
        constructors.forEach { constructor ->
            val types = constructor.parameterTypes
            assertTrue(types.none { it.name == "kotlin.jvm.internal.DefaultConstructorMarker" }, "$constructor has default arguments")
            assertTrue(types.any { HttpClientEngine::class.java.isAssignableFrom(it) }, "$constructor takes no HttpClientEngine")
        }
    }
}
