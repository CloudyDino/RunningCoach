package com.runningcoach.data

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Progression-basis fields a plan record written before 2026-12-15 holds and nothing reads since regain was removed:
 * established volume and whether a recent injury turned regain off. Every reader drops them, and a strict reader that
 * re-encodes what it read takes a record that is canonical but for them, so the next write stores it without them.
 */
internal object RetiredBasisFields {
    val NAMES = setOf("establishedVolume", "recentInjury")

    private const val BASIS = "basis"

    /** [basis] without the retired fields. */
    fun strip(basis: JsonObject): JsonObject = if (basis.keys.none { it in NAMES }) basis else JsonObject(basis.filterKeys { it !in NAMES })

    /** [element] with the retired fields dropped from every object held under a `basis` key, at any depth. */
    fun stripAll(element: JsonElement): JsonElement = stripAll(element, null)

    private fun stripAll(
        element: JsonElement,
        key: String?,
    ): JsonElement =
        when (element) {
            is JsonObject -> {
                val stripped = if (key == BASIS) strip(element) else element
                JsonObject(stripped.mapValues { (k, v) -> stripAll(v, k) })
            }
            is JsonArray -> JsonArray(element.map { stripAll(it, null) })
            else -> element
        }

    /**
     * Whether [payload] is [canonical], the [json] encoding of the value read from it, but for retired fields its basis
     * objects still hold, each in its place: an older record that is otherwise exactly canonical. False when [payload]
     * holds no retired field or does not parse.
     */
    fun canonicalButRetired(
        json: Json,
        canonical: JsonElement,
        payload: String,
    ): Boolean {
        val original =
            try {
                json.parseToJsonElement(payload)
            } catch (_: SerializationException) {
                return false
            }
        if (stripAll(original) == original) return false
        return json.encodeToString(JsonElement.serializer(), restore(canonical, original, null)) == payload
    }

    /** [canonical] with the retired fields of [original]'s basis objects put back where they were. */
    private fun restore(
        canonical: JsonElement,
        original: JsonElement,
        key: String?,
    ): JsonElement =
        when {
            canonical is JsonObject && original is JsonObject && key == BASIS -> {
                // Only the retired fields may be missing, and the rest must be in canonical order.
                if (original.keys.filter { it !in NAMES || it in canonical } != canonical.keys.toList()) {
                    canonical
                } else {
                    JsonObject(original.mapValues { (k, v) -> canonical[k]?.let { restore(it, v, k) } ?: v })
                }
            }
            canonical is JsonObject && original is JsonObject ->
                JsonObject(canonical.mapValues { (k, v) -> original[k]?.let { restore(v, it, k) } ?: v })
            canonical is JsonArray && original is JsonArray && canonical.size == original.size ->
                JsonArray(canonical.zip(original) { c, o -> restore(c, o, null) })
            else -> canonical
        }
}
