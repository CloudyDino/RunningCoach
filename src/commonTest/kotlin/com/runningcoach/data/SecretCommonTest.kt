package com.runningcoach.data

import kotlin.test.Test
import kotlin.test.assertFalse

class SecretCommonTest {
    @Test
    fun secretIsRedactedEvenWhenNestedInADataClass() {
        data class Credentials(
            val secret: Secret,
        )
        val secret = "synthetic-api-key"
        assertFalse(secret in Credentials(Secret(secret)).toString())
    }
}
