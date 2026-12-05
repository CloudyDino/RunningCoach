package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.CreateResult
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.ReplaceToken
import com.runningcoach.data.PreferencesStore
import com.runningcoach.domain.VerificationReport
import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.InMemorySecretStore
import com.runningcoach.testing.testClient
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [ReplaceWrite] keeps the prompt the user confirmed with the write it let through, so every receipt names the plan its
 * own write replaced (the plan builder's, an Away card's and the Realign card's alike), and no other.
 */
class ReplaceWriteTest {
    @TempDir
    lateinit var dir: Path

    private val prompt = ReplaceInfo("Spring Half", 12, LocalDate.of(2026, 12, 10))
    private val success =
        CreateResult.Success(
            8,
            listOf(1L),
            applied = true,
            report = VerificationReport(emptyList()),
            folderName = "Spring Half",
        )

    /** What the write lambda saw and what the callbacks got. */
    private class Seen {
        val tokens = mutableListOf<ReplaceToken?>()
        val prompts = mutableListOf<ReplaceInfo?>()
        val results = mutableListOf<Pair<CreateResult, ReplaceInfo?>>()
    }

    /**
     * A [ReplaceWrite] for [OWNER] (and [COACHED]) whose write raises [prompt] until a token comes with it, or always
     * succeeds when [prompts] is false.
     */
    private fun TestScope.replaceWrite(
        seen: Seen,
        prompts: Boolean = true,
    ): Pair<AthleteSession, ReplaceWrite<String>> {
        val services =
            AppServices(
                { FakeIntervalsServer().engine },
                InMemorySecretStore(),
                PreferencesStore(dir.resolve("preferences.json")),
                Clock.systemUTC(),
                {},
                {},
                StandardTestDispatcher(testScheduler),
            )
        val session = AthleteSession(testClient(FakeIntervalsServer()), OWNER, listOf(OWNER, COACHED), services)
        val write =
            ReplaceWrite<String>(
                backgroundScope,
                session,
                { _, _, token ->
                    seen.tokens += token
                    if (prompts && token == null) CreateResult.NeedsReplaceConfirmation(prompt, ReplaceToken(7, listOf(1L))) else success
                },
                { seen.prompts += it },
                { _, result, replaced -> seen.results += result to replaced },
                { _, failure -> throw failure },
            )
        return session to write
    }

    @Test
    fun `a confirmed write reports the prompt it replaced, and a later write without one reports none`() =
        runTest {
            val seen = Seen()
            val (_, write) = replaceWrite(seen)

            write.launch(OWNER, "plan").join()
            assertEquals(listOf<ReplaceInfo?>(prompt), seen.prompts)
            assertEquals(emptyList(), seen.results)
            write.confirm().join()

            assertEquals(listOf<Pair<CreateResult, ReplaceInfo?>>(success to prompt), seen.results)
            assertEquals(7L, seen.tokens.last()?.planId)

            val (_, plain) = replaceWrite(seen, prompts = false)
            plain.launch(OWNER, "plan").join()
            assertNull(seen.results.last().second, "a write that raised no prompt replaced nothing")
        }

    @Test
    fun `a declined prompt, or one confirmed for an athlete no longer selected, writes nothing and reports nothing`() =
        runTest {
            val seen = Seen()
            val (session, write) = replaceWrite(seen)

            write.launch(OWNER, "plan").join()
            write.decline()
            write.confirm().join()
            assertEquals(listOf<ReplaceToken?>(null), seen.tokens)
            assertNull(seen.prompts.last())

            write.launch(OWNER, "plan").join()
            session.select(COACHED)
            write.confirm().join()

            assertEquals(listOf<ReplaceToken?>(null, null), seen.tokens)
            assertEquals(emptyList(), seen.results)
        }

    private companion object {
        const val OWNER = "i1"
        const val COACHED = "i2"
    }
}
