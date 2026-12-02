package com.runningcoach.app

import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * The anchor VDOT each plan folder's paces were written from, by folder id: stored when a plan is created, or chosen
 * by the user for a folder created elsewhere. Analysis judges a plan's zones against it, not against whichever race
 * is newest, and it survives the race ageing out of the anchor candidates. Kept in its own JSON [file] beside the
 * preferences; with no file (tests, by default) it lives in memory. Use one store per file; call it off the UI thread.
 */
class PlanAnchorStore(
    private val file: Path? = null,
) {
    private var memory: Map<String, Double> = emptyMap()

    /** The stored anchor VDOT of folder [folderId], or null when none was stored. */
    @Synchronized
    fun anchorOf(folderId: Long): Double? = load()[folderId.toString()]

    /** Stores [vdot] as folder [folderId]'s anchor, replacing any earlier one. */
    @Synchronized
    fun store(
        folderId: Long,
        vdot: Double,
    ) {
        val next = load() + (folderId.toString() to vdot)
        if (file == null) {
            memory = next
            return
        }
        val dir = file.toAbsolutePath().parent
        Files.createDirectories(dir)
        val temp = Files.createTempFile(dir, file.fileName.toString(), ".tmp")
        try {
            Files.writeString(temp, AnchorJson.encodeToString(ANCHORS, next))
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun load(): Map<String, Double> =
        when {
            file == null -> memory
            Files.exists(file) -> AnchorJson.decodeFromString(ANCHORS, Files.readString(file))
            else -> emptyMap()
        }

    private companion object {
        val ANCHORS = MapSerializer(String.serializer(), Double.serializer())
        val AnchorJson = Json { prettyPrint = true }
    }
}
