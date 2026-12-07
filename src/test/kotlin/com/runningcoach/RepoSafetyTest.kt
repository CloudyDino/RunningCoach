package com.runningcoach

import com.runningcoach.data.IntervalsClient
import com.runningcoach.testing.RepoFiles
import io.ktor.client.engine.HttpClientEngine
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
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
    fun `only the network-blocked browser harness references a real Ktor engine`() {
        // This file is left out: it names the engines plainly to test its own patterns, and builds no client.
        val sources =
            RepoFiles
                .kotlinSources(tests = true)
                .map { it.file }
                .filter { it.name != "RepoSafetyTest.kt" }
                .toList()
        assertTrue(sources.any { it.name == "IntervalsClientTest.kt" }, "scan did not reach the test sources")

        val matches =
            sources.flatMap { file ->
                val text = file.readText()
                // Whole-file matching, so a call split across lines is still caught.
                forbidden.flatMap { it.findAll(text) }.map { hit ->
                    "${file.relativeTo(RepoFiles.root).invariantSeparatorsPath}: ${hit.value.trim()}"
                }
            }
        val browserHarness = "src/wasmJsTest/kotlin/com/runningcoach/testing/FetchUpstream.kt"
        assertEquals(
            listOf("$browserHarness: Js.create", "$browserHarness: io.ktor.client.engine.js"),
            matches.sorted(),
            "Only the fake-fetch harness may create the browser engine",
        )
        val harness = RepoFiles.read(browserHarness)
        assertTrue("serveFetch {\n        val fakeFetch = captureFetch()" in harness)
        assertTrue("Js.create { fetch = { input, init -> callFetch(fakeFetch, input, init) } }" in harness)
    }

    @Test
    fun `the engine patterns catch real engine usage`() {
        val engineImports = listOf("import io.ktor.client.engine.cio.CIO", "import io.ktor.client.engine.js.Js")
        val factoryCalls = listOf("CIO.create()", "HttpClient(OkHttp)", "Darwin.create { }", "HttpClient(Java) {", "HttpClient(Js)")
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

        engineImports.forEach { assertTrue(enginePackage.containsMatchIn(it), it) }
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
