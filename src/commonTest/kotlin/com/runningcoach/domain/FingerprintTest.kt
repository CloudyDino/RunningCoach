package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals

class FingerprintTest {
    @Test
    fun sha256MatchesStoredDesktopFingerprints() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", sha256Hex(""))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sha256Hex("abc"))
        assertEquals("84b642670f6d4860c2f9cbd84a814de0fc92f4ebcf426aa4a08b0bb8e0d942ab", sha256Hex("Tréning 🏃"))
        assertEquals("ffe054fe7ae0cb6dc65c3af9b61d5209f439851db43d0ba5997337df154668eb", sha256Hex("a".repeat(64)))
        assertEquals("41edece42d63e8d9bf515a9ba6932e1c20cbc9f5a5d134645adb5db1b9737ea3", sha256Hex("a".repeat(1000)))
        assertEquals("8a8de823d5ed3e12746a62ef169bcf372be0ca44f0a1236abc35df05d96928e1", sha256Hex("\uD800"))
        assertEquals(sha256Hex("A?B??"), sha256Hex("A\uD800B\uDC00\uD800"))
    }

    @Test
    fun suggestionFingerprintKeepsItsDesktopShape() {
        assertEquals(
            "rule|42|c7a6b0238a73b90977db7694a962fad2a5c0168b94467d80a7d79cbbdd21d204",
            fingerprint("rule", 42, "- 5km", listOf("heart", "↑")),
        )
    }
}
