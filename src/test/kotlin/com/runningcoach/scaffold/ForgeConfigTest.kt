package com.runningcoach.scaffold

import com.runningcoach.testing.RepoFiles
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ForgeConfigTest {
    private val config = Json.parseToJsonElement(RepoFiles.read("forge.config.json")).jsonObject

    @ParameterizedTest
    @ValueSource(strings = ["build_cmd", "tests_cmd", "lint_cmd"])
    fun `forge config field is a string command starting with the gradle wrapper`(field: String) {
        val value = assertNotNull(config[field], "forge.config.json is missing $field")
        val primitive = assertIs<JsonPrimitive>(value, "$field must be a JSON string")
        assertTrue(primitive.isString, "$field must be a JSON string, was $primitive")
        assertTrue(
            primitive.content.startsWith("./gradlew ") && primitive.content.length > "./gradlew ".length,
            "$field must start with './gradlew ' and name a task, was '${primitive.content}'",
        )
    }
}
