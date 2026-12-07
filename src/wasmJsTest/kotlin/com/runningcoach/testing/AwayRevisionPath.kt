package com.runningcoach.testing

import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.BrowserPlanWriteRecovery
import com.runningcoach.app.BrowserPlanWriting
import com.runningcoach.app.CreateResult
import com.runningcoach.app.PlanWriteRecovery
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.ReplaceToken
import com.runningcoach.app.RevisionService
import com.runningcoach.app.browserPlanWriting
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.EventDto
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.testing.upstream.AppliedPlan
import com.runningcoach.testing.upstream.FakeIntervalsUpstream
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.OTHER_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_START
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.TODAY
import com.runningcoach.testing.upstream.UpstreamState
import kotlinx.coroutines.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The production [RevisionService] applying an Away card through the browser factory: a synthetic trip on 8–9 Dec
 * takes the 8 Dec workout out of [RUNNER]'s applied plan, which is written again from today as a revised folder
 * replacing it. Five writes: folder, its one workout, apply, and the two old workouts dated today or later removed.
 * The analysis and the card's replace prompt are the review; with a write pending, a fresh attempt resumes it. Unsafe
 * variants wrap the [recovery]; the athlete's [day] can be moved on.
 */
internal class AwayRevisionPath(
    private val recovery: ((BrowserWriteJournal) -> PlanWriteRecovery)? = null,
    val day: SyntheticDay = SyntheticDay(),
) : WritePathUnderTest<AwayRevisionPath.Review> {
    /** What the user saw: the Away card, the analysis it came from and the replace prompt's token. */
    class Review(
        val card: Suggestion,
        val ctx: AcceptContext,
        val token: ReplaceToken,
    )

    override val athleteId: String = RUNNER

    // The analysis reads safety history, which a pending write blocks, so each scenario reviews once.
    private val reviews = mutableMapOf<String, Review>()

    override fun upstream(): FakeIntervalsUpstream =
        SyntheticIntervals.upstream().also { upstream ->
            upstream.edit {
                it.withEvent(
                    RUNNER,
                    EventDto(
                        id = TRIP_EVENT,
                        category = "HOLIDAY",
                        startDateLocal = "2026-12-08T00:00:00",
                        endDateLocal = "2026-12-10T00:00:00",
                        name = "Synthetic trip",
                        trainingAvailability = "UNAVAILABLE",
                    ),
                )
            }
        }

    override suspend fun seed(harness: WriteHarness) {
        harness.seedPreferences(seeded())
    }

    private fun seeded(): AppPreferences {
        val record = PlanRecord(PLAN_FOLDER, COACH, RUNNER, MethodId.DANIELS.name, requestedStartDate = PLAN_START.toString())
        return AppPreferences(ownerAthleteId = COACH, plans = mapOf(PLAN_FOLDER.toString() to record))
    }

    override suspend fun review(tab: HarnessTab): Review =
        reviews.getOrPut(tab.harness.databaseName) {
            val client = IntervalsClient(tab.harness.engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
            try {
                // Where the browser holds no history, as in the missing-history scenario, the user reviewed on the seed.
                val missing = tab.harness.storedPreferences() == null
                val session =
                    PlanReplacePath.planSession(tab, client, day) { stored -> if (missing) InMemoryPreferences(seeded()) else stored }
                val analysis = AnalysisService(session).analyse(PLAN_FOLDER, MethodId.DANIELS)
                val ctx = checkNotNull(analysis.accept)
                // The synthetic plan's workouts don't name every zone, so the card is advisory; this path tests its write.
                val card = analysis.suggestions.single { it.action is SuggestionAction.ReviseForAway }.copy(writable = true)
                val prompt = browserPlanWriting(session, tab.harness.databaseName).revisions.replacing(ctx, RUNNER)
                Review(card, ctx, (prompt as CreateResult.NeedsReplaceConfirmation).token)
            } finally {
                client.close()
            }
        }

    override suspend fun write(
        tab: HarnessTab,
        reviewed: Review,
    ): WriteOutcome {
        val client = IntervalsClient(tab.harness.engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
        return try {
            val writing = writing(tab, client)
            val pending = writing.pending(RUNNER)
            val result =
                if (pending.isEmpty()) {
                    writing.revisions.acceptAway(reviewed.card, reviewed.ctx, RUNNER, reviewed.token)
                } else {
                    writing.writer.resume(pending.single().id)
                }
            when {
                result is CreateResult.Failure && result.message in STALE_MESSAGES -> WriteOutcome.STALE
                else -> PlanReplacePath().outcome(result)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            WriteOutcome.BLOCKED
        } finally {
            client.close()
        }
    }

    /** The browser plan writers for [tab], on this path's recovery. */
    fun writing(
        tab: HarnessTab,
        client: IntervalsClient,
    ): BrowserPlanWriting {
        val journal = BrowserWriteJournal(tab.harness.databaseName, COACH)
        return browserPlanWriting(
            PlanReplacePath.planSession(tab, client, day),
            recovery?.invoke(journal) ?: BrowserPlanWriteRecovery(journal),
        )
    }

    override fun makeStale(
        state: UpstreamState,
        reviewed: Review,
    ): UpstreamState = state.withAppliedPlan(RUNNER, AppliedPlan(OTHER_FOLDER, TODAY.toString()))

    override suspend fun verifySucceeded(
        harness: WriteHarness,
        reviewed: Review,
    ) {
        val state = harness.upstream.state
        val revised =
            state.folders[COACH]
                .orEmpty()
                .values
                .filter { it.name.startsWith("Synthetic 10K plan (revised") }
        assertEquals(1, revised.size, "Expected exactly one revised folder: $revised")
        val folderId = revised.single().id
        assertEquals(listOf(6 to "Long run 18 km"), state.workoutsOf(COACH, folderId).map { it.day to it.name })
        assertEquals(folderId, state.trainingPlans[RUNNER]?.folderId)
        val left = state.eventsOf(RUNNER).map { it.id }
        assertTrue(reviewed.token.eventIds.none { it in left }, "Replaced workouts remain")
        val record = harness.storedPreferences()?.plans?.get(folderId.toString())
        assertEquals(PLAN_FOLDER, record?.revisedFrom)
        assertTrue(BrowserWriteJournal(harness.databaseName, COACH).pending().isEmpty())
    }

    override suspend fun verifyUncertainRecorded(
        harness: WriteHarness,
        reviewed: Review,
    ) {
        val pending = storedPlanWrites(harness)
        assertEquals(listOf(PLAN_FOLDER), pending.map { it.revises }, "The revision is not recorded as pending")
        assertRecordsEveryRequest(harness, pending.single())
    }

    companion object {
        const val WRITES = 5
        private const val TRIP_EVENT = 4_100L

        /** A revision refused because the applied plan, or the plan analysed, changed since the review. */
        private val STALE_MESSAGES = setOf(PlanWriter.NOT_APPLIED, RevisionService.CHANGED)
    }
}
