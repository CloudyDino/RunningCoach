package com.runningcoach.app

import com.runningcoach.data.AvailabilityCategory
import com.runningcoach.domain.Availability
import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable

/**
 * A sick, injured or holiday entry as the editor saves it (availability SPEC D12): its [category], covered days [first]
 * through [last], [availability], a LIMITED day's cap in seconds [capSec], its event [name] and its [note], null when
 * blank.
 */
@Serializable
data class SpanFields(
    val category: AvailabilityCategory,
    val first: LocalDate,
    val last: LocalDate,
    val availability: Availability,
    val capSec: Int?,
    val name: String,
    val note: String?,
    val activeInjuryReport: Boolean = false,
    val externalId: String? = null,
) {
    /** The cap that is written: only a LIMITED entry has one. */
    val cap: Int? get() = capSec.takeIf { availability == Availability.LIMITED }
}
