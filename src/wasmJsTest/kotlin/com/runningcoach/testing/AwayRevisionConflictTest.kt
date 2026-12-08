package com.runningcoach.testing

import com.runningcoach.app.BrowserPlanWriteRecovery
import com.runningcoach.app.CreateResult
import com.runningcoach.app.PendingPlanWrite
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.WriteReservations
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.MethodId
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.TODAY
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AwayRevisionConflictTest {
    @Test
    fun earlierAvailabilityReservationBlocksAwayRevision() =
        runHarnessTest {
            val path = AwayRevisionPath()
            withWriteHarness(path.upstream()) {
                path.seed(this)
                val tab = tab("A")
                val reviewed = path.review(tab)
                val client = IntervalsClient(tab.harness.engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val journal = BrowserWriteJournal(databaseName, COACH)
                    val date =
                        reviewed.token.eventDates.values
                            .first()
                    assertTrue(
                        journal.begin(
                            BrowserScopedWriteIntent(
                                "availability-edit",
                                "synthetic",
                                listOf(WriteReservations.availabilitySpan(RUNNER, date, date)),
                                "synthetic",
                            ),
                        ),
                    )

                    val result =
                        path.writing(tab, client).revisions.acceptAway(
                            reviewed.card,
                            reviewed.ctx,
                            RUNNER,
                            reviewed.token,
                        )

                    assertEquals(PlanWriter.RESERVED, assertIs<CreateResult.Failure>(result).message)
                    assertTrue(upstream.writes().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun pendingAwayRevisionBlocksLaterAvailabilityWrite() =
        runHarnessTest {
            val path = AwayRevisionPath()
            withWriteHarness(path.upstream()) {
                path.seed(this)
                val reviewed = path.review(tab("A"))
                val date =
                    reviewed.token.eventDates.values
                        .first()
                val pending =
                    PendingPlanWrite(
                        id = "pending-revision",
                        athleteId = RUNNER,
                        ownerId = COACH,
                        folderName = "Revised plan",
                        folderStart = date,
                        startDate = date,
                        apply = true,
                        method = MethodId.DANIELS,
                        revises = reviewed.token.planId,
                        confirmedPlan = reviewed.token.planId,
                        confirmedEvents = reviewed.token.eventIds.toList(),
                        confirmedEventDates = reviewed.token.eventDates,
                        workouts = emptyList(),
                        record = PlanRecord(reviewed.token.planId, COACH, RUNNER, MethodId.DANIELS.name),
                    )
                val journal = BrowserWriteJournal(databaseName, COACH)
                assertTrue(
                    journal.begin(
                        BrowserScopedWriteIntent(
                            pending.id,
                            BrowserPlanWriteRecovery.OPERATION,
                            BrowserPlanWriteRecovery.resources(pending),
                            "synthetic",
                        ),
                    ),
                )

                assertFalse(
                    journal.begin(
                        BrowserScopedWriteIntent(
                            "availability-edit",
                            "synthetic",
                            listOf(WriteReservations.availabilitySpan(RUNNER, date, date)),
                            "synthetic",
                        ),
                    ),
                )
            }
        }

    @Test
    fun mainFormatPlanWriteCanBeReadAndReleasedAfterUpgrade() =
        runHarnessTest {
            val path = AwayRevisionPath()
            withWriteHarness(path.upstream()) {
                path.seed(this)
                val date = TODAY
                val planId = 700L
                val pending =
                    PendingPlanWrite(
                        id = "legacy-plan-write",
                        athleteId = RUNNER,
                        ownerId = COACH,
                        folderName = "Replacement",
                        folderStart = date,
                        startDate = date,
                        apply = true,
                        method = MethodId.DANIELS,
                        workouts = emptyList(),
                        confirmedPlan = planId,
                        confirmedEvents = listOf(1L),
                        record = PlanRecord(planId, COACH, RUNNER, MethodId.DANIELS.name),
                    )
                val resources =
                    listOf(
                        WriteReservations.eventIntent(RUNNER, pending.id),
                        WriteReservations.plan(COACH, planId),
                        WriteReservations.calendarEvent(RUNNER, 1L),
                    )
                val details = Json.encodeToString(PendingPlanWrite.serializer(), pending)
                val legacy =
                    BrowserScopedWriteIntent(
                        pending.id,
                        BrowserPlanWriteRecovery.OPERATION,
                        resources,
                        details,
                    )
                assertFalse("confirmedEventDates" in details)
                val journal = BrowserWriteJournal(databaseName, COACH)
                assertTrue(journal.begin(legacy))

                val recovery = BrowserPlanWriteRecovery(journal)
                val restored = recovery.pending().single()

                assertEquals(pending, restored)
                assertTrue(recovery.finish(restored))
                assertTrue(journal.pending().isEmpty())
            }
        }
}
