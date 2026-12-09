package com.runningcoach.app

import kotlinx.datetime.LocalDate
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Durable write targets. Include known plan/workout links on calendar events so dependent writes can conflict.
 * The browser journal also accepts opaque preference partitions, which conflict only by exact identity.
 */
object WriteReservations {
    fun calendarEvent(
        athleteId: String,
        eventId: Long,
    ): String = encode(EVENT, athleteId, positive(eventId))

    fun linkedCalendarEvent(
        athleteId: String,
        eventId: Long,
        ownerId: String,
        folderId: Long,
        workoutId: Long,
    ): String = encode(LINKED_EVENT, athleteId, positive(eventId), ownerId, positive(folderId), positive(workoutId))

    fun eventIntent(
        athleteId: String,
        intentId: String,
    ): String = encode(INTENT, athleteId, intentId)

    fun libraryFolder(
        ownerId: String,
        folderId: Long,
    ): String = encode(FOLDER, ownerId, positive(folderId))

    fun libraryWorkout(
        ownerId: String,
        folderId: Long,
        workoutId: Long,
    ): String = encode(WORKOUT, ownerId, positive(folderId), positive(workoutId))

    /** A whole-plan operation covers the folder, all its workouts and linked events. */
    fun plan(
        ownerId: String,
        folderId: Long,
    ): String = encode(PLAN, ownerId, positive(folderId))

    fun threshold(
        athleteId: String,
        settingsId: Long,
    ): String = encode(THRESHOLD, athleteId, positive(settingsId))

    fun availabilitySpan(
        athleteId: String,
        first: LocalDate,
        last: LocalDate,
    ): String {
        require(first <= last)
        return encode(SPAN, athleteId, "$first", "$last")
    }

    /** Symmetric overlap of any two reservations, availability and threshold ones included. */
    fun conflicts(
        first: String,
        second: String,
    ): Boolean {
        require(first.isNotBlank() && second.isNotBlank())
        val a = parse(first)
        val b = parse(second)
        if (first == "*" || second == "*" || first == second) return true
        if (a == null || b == null) return false
        if (a.event != null && a.event == b.event) return true
        if (a.kind == SPAN && b.kind == SPAN && a.parts[0] == b.parts[0]) {
            return LocalDate.parse(a.parts[1]) <= LocalDate.parse(b.parts[2]) &&
                LocalDate.parse(b.parts[1]) <= LocalDate.parse(a.parts[2])
        }
        val aFolder = a.folder
        val bFolder = b.folder
        if (aFolder == null || aFolder != bFolder) return false
        if (a.kind in WHOLE_FOLDER || b.kind in WHOLE_FOLDER) return true
        return a.workout != null && a.workout == b.workout
    }

    private data class Resource(
        val kind: String,
        val parts: List<String>,
    ) {
        val event: Pair<String, String>?
            get() = if (kind == EVENT || kind == LINKED_EVENT) parts[0] to parts[1] else null
        val folder: Pair<String, String>?
            get() =
                when (kind) {
                    FOLDER, PLAN, WORKOUT -> parts[0] to parts[1]
                    LINKED_EVENT -> parts[2] to parts[3]
                    else -> null
                }
        val workout: String?
            get() =
                when (kind) {
                    WORKOUT -> parts[2]
                    LINKED_EVENT -> parts[4]
                    else -> null
                }
    }

    private fun parse(value: String): Resource? {
        val separator = value.indexOf(':')
        if (separator < 0) return null
        val kind = value.substring(0, separator)
        val count =
            when (kind) {
                EVENT, INTENT, FOLDER, PLAN, THRESHOLD -> 2
                SPAN, WORKOUT -> 3
                LINKED_EVENT -> 5
                else -> return null
            }
        val raw = value.substring(separator + 1)
        val parts = Json.decodeFromString(ListSerializer(String.serializer()), raw)
        require(parts.size == count && parts.all(String::isNotBlank) && encode(kind, *parts.toTypedArray()) == value)
        when (kind) {
            EVENT, THRESHOLD -> requirePositive(parts[1])
            FOLDER, PLAN -> requirePositive(parts[1])
            WORKOUT -> {
                requirePositive(parts[1])
                requirePositive(parts[2])
            }
            LINKED_EVENT -> {
                requirePositive(parts[1])
                requirePositive(parts[3])
                requirePositive(parts[4])
            }
            SPAN -> {
                val first = LocalDate.parse(parts[1])
                val last = LocalDate.parse(parts[2])
                require(first <= last && "$first" == parts[1] && "$last" == parts[2])
            }
        }
        return Resource(kind, parts)
    }

    private fun encode(
        kind: String,
        vararg parts: String,
    ): String {
        require(parts.all(String::isNotBlank))
        return "$kind:" + Json.encodeToString(ListSerializer(String.serializer()), parts.toList())
    }

    private fun positive(id: Long): String {
        require(id > 0)
        return "$id"
    }

    private fun requirePositive(value: String) {
        val id = value.toLong()
        require(id > 0 && "$id" == value)
    }

    private const val EVENT = "availability-event"
    private const val LINKED_EVENT = "linked-event"
    private const val INTENT = "availability-intent"
    private const val FOLDER = "library-folder"
    private const val WORKOUT = "library-workout"
    private const val PLAN = "plan"
    private const val THRESHOLD = "sport-settings"
    private const val SPAN = "availability-target"
    private val WHOLE_FOLDER = setOf(FOLDER, PLAN)
}
