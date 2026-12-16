package com.runningcoach.ui

import com.runningcoach.app.AvailabilityService
import com.runningcoach.app.DeletePreview
import com.runningcoach.app.DeletePreviewResult
import com.runningcoach.app.DeleteResult
import com.runningcoach.app.LoosePreview
import com.runningcoach.app.LoosePreviewResult
import com.runningcoach.app.LooseSaveResult
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.MovePreview
import com.runningcoach.app.MovePreviewResult
import com.runningcoach.app.MoveSaveResult
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.SpanWriteResult
import com.runningcoach.app.WorkoutDeleteService
import com.runningcoach.app.WriteCoordinator
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.DeletedWorkoutRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.DeleteCheckResult
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.LooseEditCheck
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.MoveChange
import com.runningcoach.domain.MoveCheckResult
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.VolumeUnit
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.datetime.LocalDate
import kotlinx.datetime.YearMonth
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Shared calendar holder contracts run on both JVM and wasm against fake desktop and browser profiles. The browser
 * profile supplies a journal, partial history and a required athlete time zone; the desktop profile restores without
 * one. These tests cover holder-owned state and guards; service behavior has separate platform tests.
 */
class CalendarHolderContractTest {
    /** Runs [body] once per platform profile, each with a fresh fake session, services and holder. */
    private suspend fun TestScope.bothProfiles(body: suspend Fixture.() -> Unit) {
        for (profile in CalendarFakeProfile.entries) {
            fixture(profile).body()
        }
    }

    @Test
    fun foreignRecordsAndFoldersCannotSupplyPlanDetails() =
        runTest {
            for (
            record in
            listOf(
                PlanRecord(folderId = 8L, ownerId = "other", athleteId = RUNNER, method = MethodId.DANIELS.name),
                PlanRecord(folderId = 8L, ownerId = OWNER, athleteId = "other", method = MethodId.DANIELS.name),
                PlanRecord(folderId = 9L, ownerId = OWNER, athleteId = RUNNER, method = MethodId.DANIELS.name),
            )
            ) {
                fixture(CalendarFakeProfile.BROWSER).apply {
                    session.prefs = AppPreferences(plans = mapOf("${record.folderId}" to record))
                    holder.refresh().join()
                    runCurrent()

                    assertNull(holder.state.value.methods[8L])
                    assertTrue(holder.state.value.planSettingsUnknown)
                }
            }
            fixture(CalendarFakeProfile.BROWSER).apply {
                session.folders = FOLDERS.map { it.copy(athleteId = "other") }
                session.prefs =
                    AppPreferences(
                        plans =
                            mapOf(
                                "8" to
                                    PlanRecord(8L, OWNER, RUNNER, MethodId.DANIELS.name),
                            ),
                    )
                holder.refresh().join()
                runCurrent()

                assertNull(holder.state.value.methods[8L])
                assertTrue(holder.state.value.planSettingsUnknown)
            }
        }

    @Test
    fun thePickerKeepsMethodsFromTheOwnersOtherConnectedAthletes() =
        runTest {
            fixture(CalendarFakeProfile.DESKTOP).apply {
                session.prefs =
                    AppPreferences(
                        plans =
                            mapOf(
                                "8" to
                                    PlanRecord(
                                        folderId = 8L,
                                        ownerId = OWNER,
                                        athleteId = OWNER,
                                        method = MethodId.DANIELS.name,
                                    ),
                            ),
                    )
                holder.refresh().join()
                runCurrent()

                assertEquals(MethodId.DANIELS, holder.state.value.methods[8L])
                assertTrue(holder.state.value.planSettingsUnknown)
            }
        }

    @Test
    fun missingBrowserHistoryHasNoAwayPeriodsAndUnknownPlanSettings() =
        runTest {
            fixture(CalendarFakeProfile.BROWSER).apply {
                session.prefsMissing = true
                holder.refresh().join()
                runCurrent()

                assertFalse(holder.state.value.awayUnreadable)
                assertTrue(holder.state.value.planSettingsUnknown)
            }
        }

    private fun TestScope.fixture(
        profile: CalendarFakeProfile,
        configure: (ContractCalendarServices) -> Unit = {},
        gate: CalendarEditGate? = null,
        recovery: CalendarRecovery? = null,
    ): Fixture {
        val session = ContractCalendarSession(profile)
        val services = ContractCalendarServices().apply(configure)
        val editGate = gate ?: ContractCalendarEditGate(profile)
        val calendarRecovery = recovery ?: ContractCalendarRecovery(profile)
        var moved = 0
        var deleted = 0
        val holder =
            CalendarHolder(
                session,
                backgroundScope,
                services,
                ContractTimeOffSession(session),
                editGate,
                calendarRecovery,
                onMoved = { moved++ },
                onDeleted = { deleted++ },
            )
        return Fixture(session, services, holder, profile, editGate, calendarRecovery, { moved }, { deleted })
    }

    private class Fixture(
        val session: ContractCalendarSession,
        val services: ContractCalendarServices,
        val holder: CalendarHolder,
        val platform: CalendarFakeProfile,
        val gate: CalendarEditGate,
        val recovery: CalendarRecovery,
        private val movedCount: () -> Int,
        private val deletedCount: () -> Int,
    ) {
        val moved: Int get() = movedCount()
        val deleted: Int get() = deletedCount()

        /** The applied plan's planned workout, as a chip on the grid: an event of folder 8 linked to workout 81. */
        fun chip(past: Boolean = false): DayEntry = entry(if (past) PAST_EVENT_ID else PLANNED_EVENT_ID)

        /** A calendar workout that is not part of a plan. */
        fun loose(): DayEntry = entry(LOOSE_EVENT_ID)

        private fun entry(id: Long): DayEntry =
            holder.state.value.weeks
                .flatMap { week -> week.days.flatMap { day -> day.entries } }
                .single { it.event?.id == id }
    }

    // ---------------------------------------------------------------- reads and state

    @Test
    fun refreshLoadsFoldersPlanAndMonth() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()

                val state = holder.state.value
                assertNull(state.error)
                assertEquals(8L, state.appliedPlanId)
                assertEquals(8L, state.selectedFolderId)
                assertEquals(TODAY, state.today)
                assertEquals(YearMonth(2027, 3), state.month)
                assertTrue(state.folders.any { it.id == 7L })
                assertFalse(state.awayUnreadable)
            }
        }

    @Test
    fun aWednesdayStartFolderIsMisaligned() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()

                holder.selectFolder(7).join()
                runCurrent()

                val state = holder.state.value
                assertEquals(7L, state.selectedFolderId)
                val misaligned = assertIs<FolderCalendar.Misaligned>(state.calendar)
                assertTrue("WEDNESDAY" in misaligned.error, misaligned.error)
            }
        }

    @Test
    fun unreadablePreferencesShowNoRecordsAndSaySo() =
        runTest {
            bothProfiles {
                session.prefs = null
                holder.refresh().join()
                runCurrent()

                val state = holder.state.value
                assertTrue(state.awayUnreadable)
                assertNull(state.error)
            }
        }

    @Test
    fun theRecordsReadAreScopedToTheSelectedFolder() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()

                // The read is scoped to the athlete and the selected folder, not the whole file (A-D9).
                val read = session.prefReads.last()
                assertTrue(read.contains(PreferenceResources.athlete(RUNNER)), read.toString())
                assertTrue(read.contains(PreferenceResources.plan("8")), read.toString())
            }
        }

    @Test
    fun planSettingsUnknownFollowsTheSelectedFolderRecord() =
        runTest {
            bothProfiles {
                // No record for the selected folder: its plan settings are unknown.
                holder.refresh().join()
                runCurrent()
                assertTrue(holder.state.value.planSettingsUnknown)

                // A record for the selected folder: its plan settings are known.
                session.prefs =
                    AppPreferences(
                        plans =
                            mapOf(
                                "8" to
                                    PlanRecord(
                                        folderId = 8L,
                                        ownerId = OWNER,
                                        athleteId = RUNNER,
                                        method = MethodId.DANIELS.name,
                                    ),
                            ),
                    )
                holder.refresh().join()
                runCurrent()
                assertFalse(holder.state.value.planSettingsUnknown)
            }
        }

    @Test
    fun aFailedReadLeavesTheError() =
        runTest {
            bothProfiles {
                session.planFailure = IllegalStateException("private detail")
                holder.refresh().join()
                runCurrent()

                assertEquals(LOAD_FAILED, holder.state.value.error)
            }
        }

    @Test
    fun selectingAnotherPlanClosesTheOpenEdit() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()
                holder.select(chip())
                runCurrent()
                assertNotNull(holder.state.value.move)

                holder.selectFolder(7).join()
                runCurrent()

                val state = holder.state.value
                assertEquals(7L, state.selectedFolderId)
                assertNull(state.move)
                assertNull(state.delete)
                assertNull(state.loose)
            }
        }

    @Test
    fun refreshFollowsTheAppliedPlanWhenAWriteAppliedAnother() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()
                assertEquals(8L, holder.state.value.selectedFolderId)

                session.plan = TrainingPlanDto(trainingPlanId = 7L, timezone = "UTC")
                holder.refresh().join()
                runCurrent()

                assertEquals(7L, holder.state.value.appliedPlanId)
                assertEquals(7L, holder.state.value.selectedFolderId)
            }
        }

    @Test
    fun stepMonthAndShowTodayNavigate() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()

                holder.stepMonth(1).join()
                runCurrent()
                assertEquals(YearMonth(2027, 4), holder.state.value.month)

                holder.showToday().join()
                runCurrent()
                assertEquals(YearMonth(2027, 3), holder.state.value.month)
            }
        }

    @Test
    fun todayOnTheShownMonthDoesNotReadAgain() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()
                val reads = session.eventReads

                holder.showToday().join()
                runCurrent()

                assertEquals(reads, session.eventReads)
            }
        }

    @Test
    fun anotherAthleteResetsTheCalendar() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()
                holder.select(chip())
                runCurrent()

                session.athlete.value = OWNER
                runCurrent()

                val state = holder.state.value
                // The owner's folders and their methods stay; nothing of the previous athlete is shown.
                assertTrue(state.folders.any { it.id == 8L })
                assertNull(state.selection)
                assertNull(state.move)
            }
        }

    // ---------------------------------------------------------------- move

    @Test
    fun aPlannedFutureWorkoutOfTheSelectedPlanIsMovable() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()

                assertTrue(holder.movable(chip()))
                // A past workout is not.
                assertFalse(holder.movable(chip(past = true)))
            }
        }

    @Test
    fun selectingAChipOpensItsMove() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()

                holder.select(chip())
                runCurrent()

                val move = holder.state.value.move
                assertNotNull(move)
                assertEquals(8L, move.folderId)
                assertEquals(81L, move.workoutId)
                assertEquals(MoveEntryStatus.Enabled, move.status)
            }
        }

    @Test
    fun chooseMoveDatePreviews() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()
                holder.select(chip())
                runCurrent()
                services.movePreviewResult = MovePreviewResult.Ready(movePreview(LocalDate(2027, 3, 12)))

                holder.chooseMoveDate(LocalDate(2027, 3, 12))?.join()
                runCurrent()

                val move = holder.state.value.move
                assertNotNull(move?.preview)
                assertEquals(LocalDate(2027, 3, 12), move.to)
                assertFalse(move.checking)
            }
        }

    @Test
    fun saveMoveSuccessVerifiesAndUpdatesTheDate() =
        runTest {
            bothProfiles {
                fixture(
                    platform,
                    configure = {
                        it.movePreviewResult = MovePreviewResult.Ready(movePreview(LocalDate(2027, 3, 12)))
                        it.moveSaveResult = MoveSaveResult.Success(VerificationReport(emptyList()))
                    },
                ).apply {
                    holder.refresh().join()
                    runCurrent()
                    holder.select(chip())
                    runCurrent()
                    holder.chooseMoveDate(LocalDate(2027, 3, 12))?.join()
                    runCurrent()

                    holder.saveMove()?.join()
                    runCurrent()

                    val move = holder.state.value.move
                    assertNotNull(move)
                    assertTrue(move.verified)
                    assertEquals(LocalDate(2027, 3, 12), move.date)
                    assertNull(move.preview)
                    assertEquals(1, moved)
                    assertEquals(0, deleted)
                }
            }
        }

    @Test
    fun saveMoveStaleShowsTheRefreshedPreview() =
        runTest {
            bothProfiles {
                services.movePreviewResult = MovePreviewResult.Ready(movePreview(LocalDate(2027, 3, 12)))
                services.moveSaveResult = MoveSaveResult.Stale(movePreview(LocalDate(2027, 3, 12)))
                holder.refresh().join()
                runCurrent()
                holder.select(chip())
                runCurrent()
                holder.chooseMoveDate(LocalDate(2027, 3, 12))?.join()
                runCurrent()

                holder.saveMove()?.join()
                runCurrent()

                val move = holder.state.value.move
                assertNotNull(move)
                assertEquals(CalendarHolder.STALE_MOVE, move.notice)
                assertNotNull(move.preview)
            }
        }

    @Test
    fun saveMoveFailureShowsTheError() =
        runTest {
            bothProfiles {
                services.movePreviewResult = MovePreviewResult.Ready(movePreview(LocalDate(2027, 3, 12)))
                services.moveSaveResult = MoveSaveResult.Failure("PUT", "The write failed.")
                holder.refresh().join()
                runCurrent()
                holder.select(chip())
                runCurrent()
                holder.chooseMoveDate(LocalDate(2027, 3, 12))?.join()
                runCurrent()

                holder.saveMove()?.join()
                runCurrent()

                assertEquals(
                    "The write failed.",
                    holder.state.value.move
                        ?.error,
                )
            }
        }

    @Test
    fun saveMoveExceptionSaysSoAndClearsTheOverlay() =
        runTest {
            bothProfiles {
                fixture(
                    platform,
                    configure = {
                        it.movePreviewResult = MovePreviewResult.Ready(movePreview(LocalDate(2027, 3, 12)))
                        it.moveSaveFailure = IllegalStateException("private detail")
                    },
                ).apply {
                    holder.refresh().join()
                    runCurrent()
                    holder.select(chip())
                    runCurrent()
                    holder.chooseMoveDate(LocalDate(2027, 3, 12))?.join()
                    runCurrent()

                    holder.saveMove()?.join()
                    runCurrent()

                    val move = holder.state.value.move
                    assertNotNull(move)
                    assertFalse(move.saving)
                    assertNotNull(move.error)
                    assertTrue("Saving the move failed unexpectedly" in move.error!!, move.error)
                    assertFalse(move.overlaid)
                    assertEquals(1, moved)
                }
            }
        }

    @Test
    fun cancelMoveClearsThePreview() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()
                holder.select(chip())
                runCurrent()
                holder.chooseMoveDate(LocalDate(2027, 3, 12))?.join()
                runCurrent()

                holder.cancelMove()
                runCurrent()

                val move = holder.state.value.move
                assertNotNull(move)
                assertNull(move.preview)
                assertFalse(move.checking)
            }
        }

    @Test
    fun aDeviationReasonPastTheLengthIsRefused() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()
                holder.select(chip())
                runCurrent()

                holder.setDeviationReason("x".repeat(PlanDeviations.MAX_REASON_LENGTH + 1))
                runCurrent()

                val move = holder.state.value.move
                assertNotNull(move)
                assertTrue(move.reasonTooLong)
                assertEquals("", move.reason)
            }
        }

    @Test
    fun escapeClosesThePreviewThenTheSelection() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()
                holder.select(chip())
                runCurrent()
                holder.chooseMoveDate(LocalDate(2027, 3, 12))?.join()
                runCurrent()

                holder.escape()
                runCurrent()
                assertNull(
                    holder.state.value.move
                        ?.preview,
                )

                holder.escape()
                runCurrent()
                assertNull(holder.state.value.selection)
            }
        }

    @Test
    fun aDropOntoAnotherDayPreviewsTheMove() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()

                holder.drop(chip(), LocalDate(2027, 3, 12))?.join()
                runCurrent()

                assertEquals(
                    LocalDate(2027, 3, 12),
                    holder.state.value.move
                        ?.to,
                )
            }
        }

    @Test
    fun aMonthChangeKeepsTheSelectionAndTheMoveOutcome() =
        runTest {
            bothProfiles {
                services.movePreviewResult = MovePreviewResult.Ready(movePreview(LocalDate(2027, 3, 12)))
                holder.refresh().join()
                runCurrent()
                holder.select(chip())
                runCurrent()
                holder.chooseMoveDate(LocalDate(2027, 3, 12))?.join()
                runCurrent()
                assertNotNull(
                    holder.state.value.move
                        ?.preview,
                )

                // Q6: a month change keeps the selection and the move outcome, clearing the landing.
                holder.showMonth(YearMonth(2027, 4)).join()
                runCurrent()

                val state = holder.state.value
                assertEquals(YearMonth(2027, 4), state.month)
                assertNotNull(state.selection)
                assertNotNull(state.move)
                assertEquals(emptyList(), state.move?.landing)
                assertEquals(false, state.move?.overlaid)
            }
        }

    @Test
    fun aMonthChangeResetsDismissed() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()
                holder.clearSelection()
                runCurrent()
                assertTrue(holder.state.value.dismissed)

                holder.showMonth(YearMonth(2027, 4)).join()
                runCurrent()

                assertFalse(holder.state.value.dismissed)
            }
        }

    @Test
    fun aMonthChangeClosesThePickerButKeepsTheSelection() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()
                holder.select(chip())
                runCurrent()
                holder.openMovePicker()
                assertTrue(
                    holder.state.value.move
                        ?.picking == true,
                )

                holder.showMonth(YearMonth(2027, 4)).join()
                runCurrent()

                assertNotNull(holder.state.value.selection)
                assertNotNull(holder.state.value.move)
                assertFalse(
                    holder.state.value.move
                        ?.picking == true,
                )
            }
        }

    @Test
    fun aDropWhileTheGateAnswersIsDeferredUntilItDoes() =
        runTest {
            // The web gate answers asynchronously, so a drop let go before it answers is deferred to it (A-D32/D33).
            val gate = SuspendingGate()
            fixture(
                CalendarFakeProfile.BROWSER,
                configure = { it.movePreviewResult = MovePreviewResult.Ready(movePreview(LocalDate(2027, 3, 12))) },
                gate = gate,
            ).apply {
                holder.refresh().join()
                runCurrent()

                val drop = holder.drop(chip(), LocalDate(2027, 3, 12))
                runCurrent()
                // The edit is not ready yet, so nothing is previewed and the drop is deferred.
                assertNull(drop)
                assertNull(
                    holder.state.value.move
                        ?.to,
                )

                // Once the gate answers, the deferred drop is applied.
                gate.answer.complete(Unit)
                runCurrent()
                assertEquals(
                    LocalDate(2027, 3, 12),
                    holder.state.value.move
                        ?.to,
                )
            }
        }

    @Test
    fun aStaleRefusalCannotClearTheNewSelection() =
        runTest {
            val gate = ControllableGate()
            fixture(CalendarFakeProfile.BROWSER, gate = gate).apply {
                holder.refresh().join()
                runCurrent()
                holder.select(chip())
                holder.select(loose())
                runCurrent()

                gate.answer(1, CalendarEditPreparation.Ready)
                runCurrent()
                assertNotNull(holder.state.value.loose)
                gate.answer(0, CalendarEditPreparation.Refused("older"))
                runCurrent()
                assertNotNull(holder.state.value.loose)
            }
        }

    @Test
    fun aGateAnswerAfterClearSelectionCannotReopenTheEdit() =
        runTest {
            val gate = ControllableGate()
            fixture(CalendarFakeProfile.BROWSER, gate = gate).apply {
                holder.refresh().join()
                runCurrent()
                holder.select(chip())
                holder.clearSelection()

                gate.answer(0, CalendarEditPreparation.Ready)
                runCurrent()

                assertNull(holder.state.value.selection)
                assertNull(holder.state.value.move)
            }
        }

    @Test
    fun aDeferredDropStaysWithItsEntry() =
        runTest {
            val gate = ControllableGate()
            fixture(
                CalendarFakeProfile.BROWSER,
                configure = { it.loosePreviewResult = LoosePreviewResult.Ready(loosePreview(LocalDate(2027, 3, 20))) },
                gate = gate,
            ).apply {
                holder.refresh().join()
                runCurrent()
                holder.drop(chip(), LocalDate(2027, 3, 12))
                holder.select(loose())
                runCurrent()

                gate.answer(1, CalendarEditPreparation.Ready)
                runCurrent()
                assertNull(
                    holder.state.value.loose
                        ?.to,
                )
                gate.answer(0, CalendarEditPreparation.Ready)
                runCurrent()
                assertNull(holder.state.value.move)
                assertNull(
                    holder.state.value.loose
                        ?.to,
                )
            }
        }

    @Test
    fun theSessionLockGuardsCalendarNavigation() =
        runTest {
            val locked = MutableStateFlow(true)
            fixture(CalendarFakeProfile.BROWSER).apply {
                holder.refresh().join()
                runCurrent()
                holder.withLock(LockState(listOf(LockSource(locked, locks = { it }))))
                val month = holder.state.value.month
                val reads = session.eventReads

                holder.select(chip())
                holder.showMonth(YearMonth(2027, 4)).join()
                holder.selectFolder(7).join()
                holder.drop(chip(), LocalDate(2027, 3, 12))
                holder.refresh().join()
                runCurrent()

                assertNull(holder.state.value.selection)
                assertEquals(month, holder.state.value.month)
                assertEquals(8L, holder.state.value.selectedFolderId)
                assertEquals(reads, session.eventReads)
            }
        }

    // ---------------------------------------------------------------- delete

    @Test
    fun aWorkoutIsDeletableOnlyOnTheAppliedPlan() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()

                assertTrue(holder.deletable(chip()))
                holder.selectFolder(7).join()
                runCurrent()
                // Folder 7 holds no workouts, so nothing of it is deletable.
                assertFalse(holder.deletable(chip()))
            }
        }

    @Test
    fun openDeleteCheckPreviews() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()
                holder.select(chip())
                runCurrent()
                services.deleteCheckResult = DeletePreviewResult.Ready(deletePreview(LocalDate(2027, 3, 10)))

                holder.openDeleteCheck()?.join()
                runCurrent()

                val delete = holder.state.value.delete
                assertNotNull(delete)
                assertNotNull(delete.preview)
                assertFalse(delete.checking)
            }
        }

    @Test
    fun confirmDeleteSuccessRecordsTheOutcome() =
        runTest {
            bothProfiles {
                fixture(
                    platform,
                    configure = {
                        it.deleteCheckResult = DeletePreviewResult.Ready(deletePreview(LocalDate(2027, 3, 10)))
                        it.deleteConfirmResult = DeleteResult.Success(VerificationReport(emptyList()))
                    },
                ).apply {
                    holder.refresh().join()
                    runCurrent()
                    holder.select(chip())
                    runCurrent()
                    holder.openDeleteCheck()?.join()
                    runCurrent()

                    holder.confirmDelete()?.join()
                    runCurrent()

                    val delete = holder.state.value.delete
                    assertNotNull(delete)
                    assertEquals(WORKOUT_DELETED, delete.outcome)
                    assertTrue(delete.verified)
                    assertEquals(1, deleted)
                }
            }
        }

    @Test
    fun aRefusedDeleteConfirmationSignalsNoChange() =
        runTest {
            bothProfiles {
                fixture(
                    platform,
                    configure = {
                        it.deleteCheckResult = DeletePreviewResult.Ready(deletePreview(LocalDate(2027, 3, 10)))
                        it.deleteConfirmResult = DeleteResult.NotWritable("Another write is running.")
                    },
                ).apply {
                    holder.refresh().join()
                    runCurrent()
                    holder.select(chip())
                    runCurrent()
                    holder.openDeleteCheck()?.join()
                    runCurrent()

                    holder.confirmDelete()?.join()
                    runCurrent()

                    // A refusal removed nothing, so the analysis is not marked out of date (A-D41).
                    assertEquals(0, deleted)
                }
            }
        }

    @Test
    fun unfinishedDeletesAreListedAndCheckAgainSaysSoWhenNothingChanged() =
        runTest {
            bothProfiles {
                session.prefs = unfinishedDeletePrefs()
                holder.refresh().join()
                runCurrent()

                val unfinished = holder.state.value.unfinishedDeletes
                assertEquals(1, unfinished.size)
                assertEquals(81L, unfinished.single().workoutId)
                assertFalse(unfinished.single().pending)

                // The settling changed nothing, so Check again says so.
                services.settleChanged = false
                holder.checkDeletes()?.join()
                runCurrent()
                assertEquals(CalendarHolder.STILL_NOT_KNOWN, holder.state.value.retryError)

                services.settleChanged = true
                holder.checkDeletes()?.join()
                runCurrent()
                assertNull(holder.state.value.retryError)
            }
        }

    @Test
    fun retryPastTheTodayIsMarkedPastAndRetryStaysOff() =
        runTest {
            bothProfiles {
                session.prefs = unfinishedDeletePrefs()
                holder.refresh().join()
                runCurrent()

                services.deleteRetryResult = DeleteResult.NotWritable(WorkoutDeleteService.LEFTOVER_PAST)
                holder.retryDelete(81)?.join()
                runCurrent()

                assertTrue(
                    holder.state.value.unfinishedDeletes
                        .single()
                        .past,
                )
                assertNull(holder.state.value.retryError)
            }
        }

    @Test
    fun theHolderSettlesUnfinishedDeletesAsTheCalendarFirstLoads() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()
                runCurrent()

                assertTrue(services.settledFor.contains(RUNNER), services.settledFor.toString())
            }
        }

    @Test
    fun theHolderSettlesUnfinishedDeletesWhenTheAthleteChanges() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()
                runCurrent()

                // The first athlete is settled as the calendar loads.
                assertTrue(services.settledFor.contains(RUNNER), services.settledFor.toString())

                session.athlete.value = OWNER
                runCurrent()
                runCurrent()

                // The new athlete is settled when the athlete changes.
                assertTrue(services.settledFor.contains(OWNER), services.settledFor.toString())
            }
        }

    // ---------------------------------------------------------------- loose

    @Test
    fun anUnlinkedFutureWorkoutIsALooseWorkout() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()

                assertTrue(holder.looseWorkout(loose()))
                assertFalse(holder.looseWorkout(chip()))
            }
        }

    @Test
    fun aLooseMoveSavesAndVerifies() =
        runTest {
            bothProfiles {
                fixture(
                    platform,
                    configure = {
                        it.loosePreviewResult =
                            LoosePreviewResult.Ready(
                                LoosePreview(
                                    athleteId = RUNNER,
                                    selection = 0L,
                                    eventId = LOOSE_EVENT_ID,
                                    title = "Loose run",
                                    date = LocalDate(2027, 3, 17),
                                    destination = LocalDate(2027, 3, 19),
                                    check = LooseEditCheck(emptyList(), null, emptyList()),
                                    warnings = emptyList(),
                                    snapshotFingerprint = "fp",
                                ),
                            )
                        it.looseSaveResult = LooseSaveResult.Success(VerificationReport(emptyList()))
                    },
                ).apply {
                    holder.refresh().join()
                    runCurrent()
                    holder.select(loose())
                    runCurrent()
                    holder.chooseLooseDate(LocalDate(2027, 3, 19))?.join()
                    runCurrent()

                    holder.saveLoose()?.join()
                    runCurrent()

                    val loose = holder.state.value.loose
                    assertNotNull(loose)
                    assertEquals(MOVED_AND_VERIFIED, loose.outcome)
                    assertTrue(loose.verified)
                    assertEquals(LocalDate(2027, 3, 19), loose.date)
                    assertEquals(1, moved)
                }
            }
        }

    @Test
    fun aLooseDeleteSavesAndVerifies() =
        runTest {
            bothProfiles {
                fixture(
                    platform,
                    configure = {
                        it.loosePreviewResult =
                            LoosePreviewResult.Ready(
                                LoosePreview(
                                    athleteId = RUNNER,
                                    selection = 0L,
                                    eventId = LOOSE_EVENT_ID,
                                    title = "Loose run",
                                    date = LocalDate(2027, 3, 17),
                                    destination = null,
                                    check = LooseEditCheck(emptyList(), null, emptyList()),
                                    warnings = emptyList(),
                                    snapshotFingerprint = "fp",
                                ),
                            )
                        it.looseSaveResult = LooseSaveResult.Success(VerificationReport(emptyList()))
                    },
                ).apply {
                    holder.refresh().join()
                    runCurrent()
                    holder.select(loose())
                    runCurrent()
                    holder.openLooseDelete()?.join()
                    runCurrent()

                    holder.saveLoose()?.join()
                    runCurrent()

                    val loose = holder.state.value.loose
                    assertNotNull(loose)
                    assertEquals(WORKOUT_DELETED, loose.outcome)
                    assertTrue(loose.deleted)
                    assertEquals(1, deleted)
                }
            }
        }

    @Test
    fun aBusyLooseSaveDropsThePreview() =
        runTest {
            bothProfiles {
                fixture(
                    platform,
                    configure = {
                        it.loosePreviewResult =
                            LoosePreviewResult.Ready(
                                LoosePreview(
                                    athleteId = RUNNER,
                                    selection = 0L,
                                    eventId = LOOSE_EVENT_ID,
                                    title = "Loose run",
                                    date = LocalDate(2027, 3, 17),
                                    destination = LocalDate(2027, 3, 19),
                                    check = LooseEditCheck(emptyList(), null, emptyList()),
                                    warnings = emptyList(),
                                    snapshotFingerprint = "fp",
                                ),
                            )
                        it.looseSaveResult = LooseSaveResult.Busy
                    },
                ).apply {
                    holder.refresh().join()
                    runCurrent()
                    holder.select(loose())
                    runCurrent()
                    holder.chooseLooseDate(LocalDate(2027, 3, 19))?.join()
                    runCurrent()

                    holder.saveLoose()?.join()
                    runCurrent()

                    val loose = holder.state.value.loose
                    assertNotNull(loose)
                    // Another write may have changed the calendar, so the preview is dropped (A-D47).
                    assertNull(loose.preview)
                    assertEquals(CHANGE_BUSY, loose.error)
                    assertEquals(0, moved)
                }
            }
        }

    // ---------------------------------------------------------------- spans and gestures

    @Test
    fun clickDayOpensTheSpanEditorAndEscapeClosesIt() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()

                holder.clickDay(LocalDate(2027, 3, 15))
                runCurrent()
                assertNotNull(holder.spans.state.value.editor)

                holder.escape()
                runCurrent()
                assertNull(holder.spans.state.value.editor)
            }
        }

    @Test
    fun aRangeDragOpensTheEditorOverItsDays() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()

                holder.startRange(LocalDate(2027, 3, 15))
                holder.rangeTo(LocalDate(2027, 3, 18))
                runCurrent()
                assertEquals(
                    LocalDate(2027, 3, 15),
                    holder.state.value.range
                        ?.from,
                )
                holder.endRange()
                runCurrent()

                assertNull(holder.state.value.range)
                assertNotNull(holder.spans.state.value.editor)
            }
        }

    @Test
    fun aSavedSpanStaysSelectedAcrossItsWriteReloadsAndAnotherMonth() =
        runTest {
            bothProfiles {
                holder.refresh().join()
                runCurrent()
                val locked = MutableStateFlow(true)
                holder.withLock(LockState(listOf(LockSource(locked, locks = { it }))))
                val span =
                    CalendarSpan(
                        eventId = 999L,
                        kind = SpanKind.HOLIDAY,
                        first = LocalDate(2027, 3, 15),
                        last = LocalDate(2027, 3, 18),
                        name = "Holiday",
                        note = "Ski trip",
                    )

                holder.spanWritten(SpanWriteResult.Saved(span))
                runCurrent()

                val selected = assertIs<CalendarSelection.Span>(holder.state.value.selection)
                assertEquals(999L, selected.entry.span.eventId)
                assertEquals(SPAN_SAVED, holder.state.value.spanReceipt)

                holder.showMonth(YearMonth(2027, 4))
                locked.value = false
                holder.showMonth(YearMonth(2027, 4)).join()
                runCurrent()
                holder.refresh().join()
                runCurrent()

                val reselected = assertIs<CalendarSelection.Span>(holder.state.value.selection)
                assertEquals(999L, reselected.entry.span.eventId)
                assertEquals(SPAN_SAVED, holder.state.value.spanReceipt)
            }
        }

    // ---------------------------------------------------------------- gate and recovery

    @Test
    fun browserContractsUsePartialHistoryRecoveryAndRequiredZones() =
        runTest {
            fixture(CalendarFakeProfile.BROWSER).apply {
                assertTrue(gate.partialHistory)
                assertTrue(recovery is ContractCalendarRecovery)
                assertTrue(platform.athleteZoneRequired)
                assertTrue(platform.journalWrites)
                holder.refresh().join()
                runCurrent()

                session.plan = session.plan.copy(timezone = null)
                holder.refresh().join()
                runCurrent()
                assertNotNull(holder.state.value.error)
            }
        }

    @Test
    fun theDesktopGateIsReadyWithoutSuspension() =
        runTest {
            val gate = AlwaysReadyCalendarEditGate()
            fixture(CalendarFakeProfile.DESKTOP, gate = gate).apply {
                holder.refresh().join()
                runCurrent()

                // Returned without any suspension: no runCurrent between the call and the answer.
                assertEquals(CalendarEditPreparation.Ready, gate.prepare(chip(), holder.state.value))
                assertNull(gate.startHistory())
            }
        }

    @Test
    fun theDesktopRecoveryNeverListsAnything() =
        runTest {
            val recovery = NoCalendarRecovery()
            fixture(CalendarFakeProfile.DESKTOP, recovery = recovery).apply {
                holder.refresh().join()
                runCurrent()

                assertEquals(emptyList(), recovery.state.value.pending)
                assertFalse(recovery.state.value.busy)
            }
        }

    @Test
    fun theRecoveryIsReadOnShowAndOnAthleteChange() =
        runTest {
            val recovery = CountingCalendarRecovery()
            fixture(CalendarFakeProfile.DESKTOP, recovery = recovery).apply {
                runCurrent()
                runCurrent()

                // The panels are read when the calendar shows.
                assertTrue(recovery.refreshes > 0)
                val shown = recovery.refreshes

                session.athlete.value = OWNER
                runCurrent()
                runCurrent()

                // And again when another athlete is selected.
                assertTrue(recovery.refreshes > shown)
            }
        }

    @Test
    fun refreshAlsoReadsTheRecovery() =
        runTest {
            val recovery = CountingCalendarRecovery()
            fixture(CalendarFakeProfile.BROWSER, recovery = recovery).apply {
                runCurrent()
                val before = recovery.refreshes

                holder.refresh().join()
                runCurrent()

                assertTrue(recovery.refreshes > before)
            }
        }

    @Test
    fun showSerialisesDeleteSettlingAndRecoveryRefresh() =
        runTest {
            fixture(CalendarFakeProfile.BROWSER).apply {
                services.settleBarrier = CompletableDeferred()
                runCurrent()
                val recovery = recovery as ContractCalendarRecovery
                assertTrue(services.settleStarted.isCompleted)
                assertFalse(recovery.state.value.busy)
                assertEquals(0, recovery.refreshes)

                services.settleBarrier?.complete(Unit)
                runCurrent()
                assertEquals(1, recovery.refreshes)
                assertFalse(recovery.state.value.busy)
                assertNull(recovery.state.value.message)
            }
        }

    @Test
    fun aWriteReadsTheRecoveryAgain() =
        runTest {
            val recovery = CountingCalendarRecovery()
            fixture(
                CalendarFakeProfile.DESKTOP,
                configure = {
                    it.movePreviewResult = MovePreviewResult.Ready(movePreview(LocalDate(2027, 3, 12)))
                    it.moveSaveResult = MoveSaveResult.Success(VerificationReport(emptyList()))
                },
                recovery = recovery,
            ).apply {
                holder.refresh().join()
                runCurrent()
                holder.select(chip())
                runCurrent()
                holder.chooseMoveDate(LocalDate(2027, 3, 12))?.join()
                runCurrent()
                val written = recovery.refreshes

                holder.saveMove()?.join()
                runCurrent()
                runCurrent()

                // The write may have left a pending edit, so the panels read again.
                assertTrue(recovery.refreshes > written)
            }
        }

    @Test
    fun confirmingAPendingEditChecksItAndReadsTheCalendarAgain() =
        runTest {
            val recovery = CountingCalendarRecovery()
            fixture(CalendarFakeProfile.DESKTOP, recovery = recovery).apply {
                holder.refresh().join()
                runCurrent()
                runCurrent()
                val reads = session.planReads

                holder.confirmPendingEdit(CalendarPendingEdit("edit-1", "Move", false, RUNNER))?.join()
                runCurrent()

                assertEquals(listOf("edit-1"), recovery.confirmed)
                // The calendar reads again after the checked edit settles.
                assertTrue(session.planReads > reads)
            }
        }

    @Test
    fun aSettledDeletionReadsTheCalendarAgain() =
        runTest {
            bothProfiles {
                session.prefs = unfinishedDeletePrefs()
                holder.refresh().join()
                runCurrent()
                runCurrent()

                services.settleChanged = true
                val reads = session.planReads

                holder.checkDeletes()?.join()
                runCurrent()
                runCurrent()

                // The settling changed a deletion, so the read it settled shows again.
                assertTrue(session.planReads > reads)
            }
        }

    // ---------------------------------------------------------------- fixtures

    private fun unfinishedDeletePrefs() =
        AppPreferences(
            plans =
                mapOf(
                    "8" to
                        PlanRecord(
                            folderId = 8L,
                            ownerId = OWNER,
                            athleteId = RUNNER,
                            method = MethodId.DANIELS.name,
                            deletedWorkouts =
                                mapOf(
                                    81L to
                                        DeletedWorkoutRecord(
                                            "2027-03-10",
                                            RUNNER,
                                            PLANNED_EVENT_ID,
                                            DeletionState.EVENT_REMOVED,
                                        ),
                                ),
                        ),
                ),
        )
}

/** The platform the fake session and services stand in for; see UNIFY_PLAN §3.6. */
private enum class CalendarFakeProfile(
    val partialHistory: Boolean,
    val journalWrites: Boolean,
    val athleteZoneRequired: Boolean,
) {
    DESKTOP(partialHistory = false, journalWrites = false, athleteZoneRequired = false),
    BROWSER(partialHistory = true, journalWrites = true, athleteZoneRequired = true),
}

/** The fake engine exists only to build the client the session port names. */
@OptIn(InternalAPI::class)
private object CalendarNeverEngine : HttpClientEngine {
    override val coroutineContext: CoroutineContext = EmptyCoroutineContext
    override val dispatcher: CoroutineDispatcher = Dispatchers.Unconfined
    override val config = HttpClientEngineConfig()

    override suspend fun execute(data: HttpRequestData): HttpResponseData = throw AssertionError("The contract tests never send HTTP.")

    override fun close() = Unit
}

/** A [CalendarSession] fake recording what the holder asks of it, for either platform profile. */
private class ContractCalendarSession(
    val platform: CalendarFakeProfile,
) : CalendarSession {
    val athlete = MutableStateFlow(RUNNER)
    override val selectedAthleteId: StateFlow<String> = athlete
    override val selectionEpoch: Long = 0L
    override val writes = WriteCoordinator()
    override val client = IntervalsClient(CalendarNeverEngine, ApiCredentials("key", oauth = true), IntervalsClient.BASE_URL, {}, {})
    override val ownerId = OWNER
    override val athleteIds = listOf(OWNER, RUNNER)
    override val athleteName: (String) -> String = { if (it == RUNNER) "Synthetic Runner" else "Coach" }
    override val oauth = true

    var plan: TrainingPlanDto = TrainingPlanDto(trainingPlanId = 8L, timezone = "UTC")
    var planFailure: Exception? = null
    var prefs: AppPreferences? = AppPreferences(plans = emptyMap())
    val logs = mutableListOf<String>()

    /** The preference partitions each [loadPreferences] read asked for, in order. */
    val prefReads = mutableListOf<Set<String>>()

    /** How many times the applied plan has been read, so a reread after a settle or a confirmed edit shows. */
    var planReads = 0
    var eventReads = 0

    override suspend fun trainingPlan(athleteId: String): TrainingPlanDto {
        planReads++
        return planFailure?.let { throw it } ?: plan
    }

    override suspend fun today() = TODAY

    override fun today(plan: TrainingPlanDto): LocalDate {
        require(!platform.athleteZoneRequired || !plan.timezone.isNullOrBlank()) { "athlete zone required" }
        return TODAY
    }

    override fun deviceToday() = TODAY

    var folders = FOLDERS
    var prefsMissing = false

    override suspend fun ownerFolders() = folders

    override suspend fun folderWorkouts(folderId: Long) = WORKOUTS[folderId].orEmpty()

    override suspend fun events(
        from: LocalDate,
        to: LocalDate,
    ): List<CalendarEvent> {
        eventReads++
        return EVENTS
    }

    override suspend fun eventsWithLookback(
        from: LocalDate,
        to: LocalDate,
    ): List<CalendarEvent> = EVENTS

    override suspend fun eventsOverlapping(
        from: LocalDate,
        to: LocalDate,
        athleteId: String,
    ) = EVENTS

    override suspend fun activities(
        from: LocalDate,
        to: LocalDate,
    ): List<RunActivity> = emptyList()

    override suspend fun withIntervals(
        runs: List<RunActivity>,
        ids: Set<String>,
    ) = runs

    override suspend fun loadPreferences(resources: Set<String>): AppPreferences {
        prefReads += resources
        if (prefsMissing) {
            throw PreferencesException(
                "Browser safety history is missing; writes cannot continue",
                IllegalStateException(),
                missing = true,
            )
        }
        return prefs ?: throw PreferencesException("unreadable", IllegalStateException("private detail"))
    }

    override fun log(message: String) {
        logs += message
    }

    override fun loadErrorText(e: IntervalsApiException) = e.message.orEmpty()
}

/** A [CalendarServices] fake recording what the holder asks of it and answering with canned results. */
private class ContractCalendarServices : CalendarServices {
    val settledFor = mutableListOf<String>()
    var settleChanged = false
    var moveStatus: MoveEntryStatus = MoveEntryStatus.Enabled
    var movePreviewResult: MovePreviewResult = MovePreviewResult.Disabled("No preview.")
    var moveSaveResult: MoveSaveResult = MoveSaveResult.NotWritable("Nothing to save.")
    var moveSaveFailure: Exception? = null
    var deleteStatus: MoveEntryStatus = MoveEntryStatus.Enabled
    var deleteCheckResult: DeletePreviewResult = DeletePreviewResult.Disabled("No check.")
    var deleteConfirmResult: DeleteResult = DeleteResult.NotWritable("Nothing to confirm.")
    var deleteRetryResult: DeleteResult = DeleteResult.NotWritable("Nothing to retry.")
    var looseStatus: MoveEntryStatus = MoveEntryStatus.Enabled
    var loosePreviewResult: LoosePreviewResult = LoosePreviewResult.Disabled("No preview.")
    var looseSaveResult: LooseSaveResult = LooseSaveResult.NotWritable("Nothing to save.")
    val settleStarted = CompletableDeferred<Unit>()
    var settleBarrier: CompletableDeferred<Unit>? = null

    override suspend fun moveStatus(
        folderId: Long,
        workoutId: Long,
    ) = moveStatus

    override suspend fun movePreview(
        folderId: Long,
        workoutId: Long,
        date: LocalDate,
    ) = movePreviewResult

    override suspend fun moveSave(
        preview: MovePreview,
        accepted: Boolean,
        reason: String,
        athleteId: String,
    ): MoveSaveResult {
        moveSaveFailure?.let { throw it }
        return moveSaveResult
    }

    override suspend fun deleteStatus(
        folderId: Long,
        workoutId: Long,
    ) = deleteStatus

    override suspend fun deleteCheck(
        folderId: Long,
        workoutId: Long,
    ) = deleteCheckResult

    override suspend fun deleteConfirm(
        preview: DeletePreview,
        athleteId: String,
    ) = deleteConfirmResult

    override suspend fun deleteRetry(
        folderId: Long,
        workoutId: Long,
        athleteId: String,
    ) = deleteRetryResult

    override suspend fun settleDeletes(athleteId: String): Boolean {
        settledFor += athleteId
        settleStarted.complete(Unit)
        settleBarrier?.await()
        return settleChanged
    }

    override suspend fun looseStatus(
        eventId: Long,
        date: LocalDate,
    ) = looseStatus

    override suspend fun loosePreview(
        eventId: Long,
        date: LocalDate,
        destination: LocalDate?,
    ) = loosePreviewResult

    override suspend fun looseSave(
        preview: LoosePreview,
        athleteId: String,
    ) = looseSaveResult
}

/** A [CalendarRecovery] fake that counts its reads and records the edits it checked. */
private class CountingCalendarRecovery : CalendarRecovery {
    var refreshes = 0
    val confirmed = mutableListOf<String>()

    override val state = MutableStateFlow(CalendarRecoveryState())

    override suspend fun refresh() {
        refreshes++
    }

    override suspend fun confirmChecked(edit: CalendarPendingEdit) {
        confirmed += edit.id
    }
}

/** A [TimeOffSession] fake over the fake calendar session, for the holder's span editor. */
private class ContractTimeOffSession(
    private val calendar: ContractCalendarSession,
) : TimeOffSession {
    override val selectedAthleteId get() = calendar.selectedAthleteId
    override val selectionEpoch get() = calendar.selectionEpoch
    override val oauth = true
    override val availability = AvailabilityService(calendar, null, null)

    override suspend fun today() = calendar.today()

    override fun fallbackToday() = TODAY

    override suspend fun eventsOverlapping(
        from: LocalDate,
        to: LocalDate,
        athleteId: String,
    ) = calendar.events(from, to)

    override suspend fun athleteSettings(athleteId: String) = AthleteSettings()

    override suspend fun updateAthleteSettings(
        athleteId: String,
        transform: (AthleteSettings) -> AthleteSettings,
    ) = transform(AthleteSettings())

    override fun loadErrorText(e: IntervalsApiException) = e.message.orEmpty()
}

/** The browser profile really suspends while partial history is checked; desktop remains synchronous. */
private class ContractCalendarEditGate(
    private val profile: CalendarFakeProfile,
) : CalendarEditGate {
    private val mutable = MutableStateFlow(CalendarEditGateStatus())
    override val status: StateFlow<CalendarEditGateStatus> = mutable
    override val partialHistory = profile.partialHistory

    override suspend fun prepare(
        entry: DayEntry,
        calendar: CalendarState,
    ): CalendarEditPreparation {
        if (profile.partialHistory) {
            mutable.value = CalendarEditGateStatus(loading = true)
            yield()
        }
        mutable.value = CalendarEditGateStatus()
        return CalendarEditPreparation.Ready
    }

    override fun startHistory(): Job? = null

    override fun chooseMethod(method: MethodId) = Unit

    override fun reset() {
        mutable.value = CalendarEditGateStatus()
    }
}

/** A journal-backed recovery fake for the browser profile and an empty recovery for desktop. */
private class ContractCalendarRecovery(
    private val profile: CalendarFakeProfile,
) : CalendarRecovery {
    private val journal = mutableListOf<String>()
    var refreshes = 0
    override val state = MutableStateFlow(CalendarRecoveryState())

    override suspend fun refresh() {
        refreshes++
        state.value = state.value.copy(busy = true)
        if (profile.journalWrites) yield()
        state.value = state.value.copy(pending = journal.map { CalendarPendingEdit(it, it, false, RUNNER) }, busy = false)
    }

    override suspend fun confirmChecked(edit: CalendarPendingEdit) {
        journal.remove(edit.id)
        state.value = state.value.copy(pending = journal.map { CalendarPendingEdit(it, it, false, RUNNER) })
    }
}

/** Gate with independently completed answers, used to return preparations out of selection order. */
private class ControllableGate : CalendarEditGate {
    private val mutable = MutableStateFlow(CalendarEditGateStatus())
    override val status: StateFlow<CalendarEditGateStatus> = mutable
    override val partialHistory = true
    private val answers = mutableListOf<CompletableDeferred<CalendarEditPreparation>>()

    override suspend fun prepare(
        entry: DayEntry,
        calendar: CalendarState,
    ): CalendarEditPreparation {
        val answer = CompletableDeferred<CalendarEditPreparation>()
        answers += answer
        mutable.value = CalendarEditGateStatus(loading = true)
        return answer.await()
    }

    fun answer(
        call: Int,
        preparation: CalendarEditPreparation,
    ) {
        answers[call].complete(preparation)
        mutable.value = CalendarEditGateStatus()
    }

    override fun startHistory(): Job? = null

    override fun chooseMethod(method: MethodId) = Unit

    override fun reset() {
        mutable.value = CalendarEditGateStatus()
    }
}

/** A [CalendarEditGate] that answers asynchronously, like the web's, once [answer] completes. */
private class SuspendingGate : CalendarEditGate {
    private val mutable = MutableStateFlow(CalendarEditGateStatus())
    override val status: StateFlow<CalendarEditGateStatus> = mutable

    override val partialHistory = true

    /** Completes to let [prepare] answer. */
    val answer = CompletableDeferred<Unit>()

    override suspend fun prepare(
        entry: DayEntry,
        calendar: CalendarState,
    ): CalendarEditPreparation {
        answer.await()
        return CalendarEditPreparation.Ready
    }

    override fun startHistory(): Job? = null

    override fun chooseMethod(method: MethodId) = Unit

    override fun reset() = Unit
}

private const val OWNER = "coach"
private const val RUNNER = "runner"
private const val PLANNED_EVENT_ID = 601L
private const val PAST_EVENT_ID = 602L
private const val LOOSE_EVENT_ID = 701L
private val TODAY = LocalDate(2027, 3, 3)

private val FOLDERS =
    listOf(
        FolderSnapshot(id = 8L, name = "Monday plan", startDate = LocalDate(2027, 3, 1), athleteId = OWNER),
        FolderSnapshot(id = 7L, name = "Wednesday plan", startDate = LocalDate(2027, 3, 3), athleteId = OWNER),
    )

private val WORKOUTS =
    mapOf(8L to listOf(PlanWorkout(id = 81L, folderId = 8L, day = 0, name = "Easy", description = null, doc = null)))

private val EVENTS =
    listOf(
        CalendarEvent(
            id = PLANNED_EVENT_ID,
            category = CalendarEvent.WORKOUT,
            date = LocalDate(2027, 3, 10),
            name = "Easy",
            planFolderId = 8L,
            planWorkoutId = 81L,
            type = "Run",
        ),
        CalendarEvent(
            id = PAST_EVENT_ID,
            category = CalendarEvent.WORKOUT,
            date = LocalDate(2027, 3, 1),
            name = "Easy (past)",
            planFolderId = 8L,
            planWorkoutId = 81L,
            type = "Run",
        ),
        CalendarEvent(
            id = LOOSE_EVENT_ID,
            category = CalendarEvent.WORKOUT,
            date = LocalDate(2027, 3, 17),
            name = "Loose run",
            planFolderId = null,
            planWorkoutId = null,
            type = "Run",
        ),
    )

private fun movePreview(date: LocalDate) =
    MovePreview(
        folderId = 8L,
        athleteId = RUNNER,
        sourceWorkoutId = 81L,
        destination = date,
        check =
            MoveCheckResult(
                resultingPlan = null,
                changes = listOf(MoveChange(workoutId = 81L, receivingWorkoutId = 81L, title = "Easy", from = TODAY, to = date)),
                hardBlocks = emptyList(),
                violations = emptyList(),
                weekVolumes = emptyList(),
            ),
        snapshotFingerprint = "fp",
    )

private fun loosePreview(date: LocalDate) =
    LoosePreview(
        athleteId = RUNNER,
        selection = 0L,
        eventId = LOOSE_EVENT_ID,
        title = "Loose run",
        date = LocalDate(2027, 3, 17),
        destination = date,
        check = LooseEditCheck(emptyList(), null, emptyList()),
        warnings = emptyList(),
        snapshotFingerprint = "fp",
    )

private fun deletePreview(date: LocalDate) =
    DeletePreview(
        folderId = 8L,
        athleteId = RUNNER,
        selection = 0L,
        workoutId = 81L,
        title = "Easy",
        date = date,
        eventId = PLANNED_EVENT_ID,
        check = DeleteCheckResult(emptyList(), null, emptyList(), VolumeUnit.DISTANCE_M),
        snapshotFingerprint = "fp",
    )
