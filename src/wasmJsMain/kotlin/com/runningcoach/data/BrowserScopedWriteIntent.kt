package com.runningcoach.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Durable operation identity and the resources whose outcome may still be changing upstream. */
@Serializable
internal data class BrowserScopedWriteIntent(
    val id: String,
    val operation: String,
    val resources: List<String>,
    val details: String,
) {
    init {
        require(id.isNotBlank() && operation.isNotBlank() && details.isNotBlank())
        require(resources.isNotEmpty() && resources.all { it.isNotBlank() } && resources.distinct().size == resources.size)
    }

    fun encode(): String = Json.encodeToString(serializer(), this)
}
