package com.runningcoach.ui

import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.METERS_PER_MILE
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Holder-level projection flows: calendar reload, plan-start edits and the projected-anchor form action. */
class GeneratorProjectionHolderTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun projectedCardSelectionRecomputesOnStartChangesAndSurvivesReload() =
        runTest {
            val bed = GeneratorTestbed(dir)
            bed.athlete(OWNER, events = futurePlanEvents(bed), appliedPlanId = APPLIED_FOLDER)
            val (session, holder) = bed.holder(this)
            try {
                holder.load().join()
                holder.setStartDate(bed.start.plusWeeks(6).toKotlinLocalDate())

                val projected =
                    assertNotNull(
                        holder.state.value.projectedFigures
                            ?.projectedAnchor,
                    )
                val base = assertNotNull(holder.state.value.baseAnchor)
                assertTrue(holder.state.value.anchorProjected)

                holder.selectAnchor(base)
                assertEquals(base, holder.state.value.selectedAnchor)
                assertFalse(holder.state.value.anchorProjected)

                // This is the action the projected Fitness anchor card calls after choosing the measured anchor.
                holder.selectAnchor(projected)
                assertEquals(projected, holder.state.value.selectedAnchor)
                assertTrue(holder.state.value.anchorEdited)
                assertTrue(holder.state.value.anchorProjected)

                holder.reload().join()

                assertEquals(projected, holder.state.value.selectedAnchor, "the current projected card choice stays selected")
                assertTrue(holder.state.value.anchorEdited, "the user's projected-card choice remains explicit")
                assertTrue(holder.state.value.anchorProjected)

                holder.setStartDate(bed.today.toKotlinLocalDate())

                assertEquals(null, holder.state.value.projectedFigures)
                assertFalse(holder.state.value.anchorProjected)
                assertEquals(base, holder.state.value.selectedAnchor, "a projected choice reverts to its measured base")
            } finally {
                session.close()
            }
        }

    @Test
    fun measuredAnchorChoiceSurvivesReloadWhileItRemainsACandidate() =
        runTest {
            val bed = GeneratorTestbed(dir)
            bed.athlete(OWNER, events = futurePlanEvents(bed), appliedPlanId = APPLIED_FOLDER)
            bed.store.save(
                AppPreferences(
                    athletes =
                        mapOf(
                            OWNER to
                                AthleteSettings(
                                    manualRaceResults = listOf(ManualRaceRecord("2026-12-08", FIVE_K_M, 1560.0)),
                                ),
                        ),
                ),
            )
            val (session, holder) = bed.holder(this)
            try {
                holder.load().join()
                holder.setStartDate(bed.start.plusWeeks(6).toKotlinLocalDate())
                val measured =
                    holder.state.value.candidates
                        .first { it.source == AnchorSource.MANUAL }

                holder.selectAnchor(measured)
                holder.reload().join()

                assertEquals(measured, holder.state.value.selectedAnchor)
                assertTrue(holder.state.value.anchorEdited)
                assertFalse(holder.state.value.anchorProjected)
            } finally {
                session.close()
            }
        }

    private fun futurePlanEvents(bed: GeneratorTestbed): String =
        (0 until 6)
            .flatMap { week ->
                listOf(0, 1, 3, 6).mapIndexed { index, day ->
                    val id = week * 10L + index
                    val date = bed.start.plusWeeks(week.toLong()).plusDays(day.toLong())
                    val name = if (index == 0) "Time trial" else "Easy run"
                    """{"id":$id,"category":"WORKOUT","start_date_local":"${date}T00:00:00","name":"$name","type":"Run","distance_target":${5 * METERS_PER_MILE},"plan_folder_id":$APPLIED_FOLDER,"plan_workout_id":$id}"""
                }
            }.joinToString(",", "[", "]")

    private companion object {
        const val APPLIED_FOLDER = 881L
        const val OWNER = GeneratorTestbed.OWNER
    }
}
