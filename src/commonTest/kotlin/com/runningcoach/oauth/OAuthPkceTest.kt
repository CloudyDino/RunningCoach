package com.runningcoach.oauth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class OAuthPkceTest {
    @Test
    fun challengeMatchesRfc7636AppendixB() {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", pkceS256Challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
    }

    @Test
    fun secretsAre256BitUrlSafeAndDistinct() {
        val values = List(20) { newOAuthSecret() }
        assertTrue(values.all { it.matches(Regex("[A-Za-z0-9_-]{43}")) }, "$values")
        assertEquals(values.size, values.toSet().size)
        assertNotEquals(values[0], pkceS256Challenge(values[0]))
    }

    @Test
    fun authorizeUrlIsFormEncodedIdenticallyOnEveryTarget() {
        assertEquals(
            "https://intervals.icu/oauth/authorize?client_id=id+%26*%7E%21%27%28%29" +
                "&redirect_uri=https%3A%2F%2Fcloudydino.github.io%2FRunningCoach%2F" +
                "&scope=ACTIVITY%3AREAD%2CWELLNESS%3AREAD%2CCALENDAR%3AWRITE%2CLIBRARY%3AWRITE%2CSETTINGS%3AWRITE" +
                "&state=a%2Bb%2Fc%3D&code_challenge=ch%C3%A9&code_challenge_method=S256",
            oauthAuthorizeUrl("id &*~!'()", "https://cloudydino.github.io/RunningCoach/", "a+b/c=", "ché"),
        )
    }
}
