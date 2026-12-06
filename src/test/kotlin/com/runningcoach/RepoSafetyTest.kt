package com.runningcoach

import com.runningcoach.data.IntervalsClient
import com.runningcoach.testing.RepoFiles
import io.ktor.client.engine.HttpClientEngine
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/** Guards that tests can never reach the live intervals.icu API. */
class RepoSafetyTest {
    private val engines = listOf("CIO", "OkHttp", "Apache5?", "Darwin", "Java", "Js")
    private val enginePackage = Regex("""io\.ktor\.client\.engine\.(cio|okhttp|java|apache5?|darwin|js)\b""")
    private val engineFactory =
        Regex(
            """\b(""" + engines.joinToString("|") + """)\s*\.\s*(create|config)\b|""" +
                """HttpClient\s*\(\s*(""" + engines.joinToString("|") + """)\b""",
        )

    // A client built with no argument, only a config block, or a named block names no engine, so Ktor loads the
    // real one from the classpath (ktor-client-cio is a runtime dependency).
    private val engineLessClient = Regex("""\bHttpClient\s*(\(\s*\)|\{|\(\s*block\s*=)""")
    private val forbidden = listOf(enginePackage, engineFactory, engineLessClient)

    @Test
    fun `no test source references a real Ktor engine`() {
        // This file is left out: it names the engines plainly to test its own patterns, and builds no client.
        val sources =
            RepoFiles.root
                .walkTopDown()
                .onEnter { it == RepoFiles.root || it.name !in setOf(".git", ".gradle", ".kotlin", ".idea", ".sdlc", "build", "out") }
                .filter { it.isDirectory && it.name == "kotlin" && it.parentFile?.parentFile?.name == "src" }
                .filter { it.parentFile.name.contains("test", ignoreCase = true) }
                .flatMap { it.walkTopDown() }
                .filter { it.isFile && it.extension == "kt" && it.name != "RepoSafetyTest.kt" }
                .toList()
        assertTrue(sources.any { it.name == "IntervalsClientTest.kt" }, "scan did not reach the test sources")

        val offenders =
            sources.flatMap { file ->
                val text = file.readText()
                // Whole-file matching, so a call split across lines is still caught.
                forbidden.flatMap { it.findAll(text) }.map { hit ->
                    val line = text.take(hit.range.first).count { it == '\n' } + 1
                    "${file.relativeTo(RepoFiles.root)}:$line: ${hit.value.trim()}"
                }
            }
        assertTrue(offenders.isEmpty(), "Real Ktor engine referenced in tests:\n${offenders.joinToString("\n")}")
    }

    @Test
    fun `the engine patterns catch real engine usage`() {
        val engineImport = "import io.ktor.client.engine.cio.CIO"
        val factoryCalls = listOf("CIO.create()", "HttpClient(OkHttp)", "Darwin.create { }", "HttpClient(Java) {")
        val engineLessCalls =
            listOf(
                "HttpClient()",
                "HttpClient {",
                "HttpClient{ expectSuccess = true }",
                "HttpClient(\n)",
                "HttpClient( ) {",
                "HttpClient(block = {",
            )
        val engineBackedCalls =
            listOf("HttpClient(engine)", "HttpClient(server.engine)", "HttpClient(MockEngine { respondOk() })", "IntervalsClient(engine,")

        assertTrue(enginePackage.containsMatchIn(engineImport), engineImport)
        factoryCalls.forEach { assertTrue(engineFactory.containsMatchIn(it), it) }
        engineLessCalls.forEach { assertTrue(engineLessClient.containsMatchIn(it), it) }
        engineBackedCalls.forEach { call ->
            assertTrue(forbidden.none { it.containsMatchIn(call) }, "MockEngine-backed construction must pass: $call")
        }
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
