package com.runningcoach.data

import com.github.javakeyring.BackendNotSupportedException
import com.github.javakeyring.Keyring
import com.github.javakeyring.PasswordAccessException
import com.github.javakeyring.internal.KeyringBackend
import com.runningcoach.testing.TEST_API_KEY
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Drives [KeyringSecretStore] through the real [Keyring] facade over a stub backend; no OS secret store is touched. */
class KeyringSecretStoreTest {
    private val backend = StubBackend()
    private val store = KeyringSecretStore(SERVICE) { keyringOn(backend) }

    @Test
    fun `a stored secret is read back and every keyring is closed`() {
        backend.stored = TEST_API_KEY

        assertEquals(TEST_API_KEY, store.read(API_KEY_ACCOUNT))
        store.write(API_KEY_ACCOUNT, TEST_API_KEY)
        store.delete(API_KEY_ACCOUNT)

        assertEquals(listOf("get", "set", "delete"), backend.calls)
        assertEquals(3, backend.closed)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "No stored credentials match $SERVICE account: $API_KEY_ACCOUNT",
            "The specified item could not be found in the keychain.",
            "Error code 1168",
            "Password not Found",
            "Password is not in wallet",
        ],
    )
    fun `a missing entry reads as null`(message: String) {
        backend.failure = message

        assertNull(store.read(API_KEY_ACCOUNT))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "Failed to get credential. User interaction is not allowed.",
            "Error code 5",
            "Error code 11680",
            "Too many stored credentials match $SERVICE account: $API_KEY_ACCOUNT",
        ],
    )
    fun `a denied or failed read is a secret store error, not a missing entry`(message: String) {
        backend.failure = message

        val error = assertFailsWith<SecretStoreException> { store.read(API_KEY_ACCOUNT) }

        assertTrue(error.message!!.startsWith("OS secret store unavailable"), error.message)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "No password to delete. No stored credentials match $SERVICE account: $API_KEY_ACCOUNT",
            "No stored credentials match $SERVICE account: $API_KEY_ACCOUNT",
            "Error code 1168",
            "Password cannot be deleted, it is not in wallet",
        ],
    )
    fun `deleting a missing entry does nothing`(message: String) {
        backend.failure = message

        store.delete(API_KEY_ACCOUNT)

        assertEquals(listOf("delete"), backend.calls)
    }

    @ParameterizedTest
    @ValueSource(strings = ["No password to delete. Failed to get credential. User interaction is not allowed.", "Error code 5"])
    fun `a denied delete is a secret store error`(message: String) {
        backend.failure = message

        assertFailsWith<SecretStoreException> { store.delete(API_KEY_ACCOUNT) }
    }

    @Test
    fun `a failed write is a secret store error without the secret`() {
        backend.failure = "Failed to set credential. User interaction is not allowed."

        val error = assertFailsWith<SecretStoreException> { store.write(API_KEY_ACCOUNT, TEST_API_KEY) }

        generateSequence<Throwable>(error) { it.cause }.forEach { assertFalse(it.toString().contains(TEST_API_KEY), it.toString()) }
    }

    @Test
    fun `an unavailable backend is a secret store error for every operation`() {
        val unavailable = KeyringSecretStore(SERVICE) { throw BackendNotSupportedException("No available keyring backend found") }

        assertFailsWith<SecretStoreException> { unavailable.read(API_KEY_ACCOUNT) }
        assertFailsWith<SecretStoreException> { unavailable.write(API_KEY_ACCOUNT, TEST_API_KEY) }
        assertFailsWith<SecretStoreException> { unavailable.delete(API_KEY_ACCOUNT) }
    }

    @Test
    fun `Settings names the OS store the key is kept in (SPEC AC 121)`() {
        assertEquals("macOS Keychain", secretStoreLocation("Mac OS X"))
        assertEquals("Windows Credential Manager", secretStoreLocation("Windows 11"))
        assertEquals("Secret Service", secretStoreLocation("Linux"))
    }

    /** Every operation throws [failure] when set; otherwise reads return [stored]. */
    private class StubBackend : KeyringBackend {
        var failure: String? = null
        var stored: String? = null
        val calls = mutableListOf<String>()
        var closed = 0

        private fun call(name: String) {
            calls += name
            failure?.let { throw PasswordAccessException(it) }
        }

        override fun getPassword(
            service: String,
            account: String,
        ): String {
            call("get")
            return checkNotNull(stored)
        }

        override fun setPassword(
            service: String,
            account: String,
            password: String,
        ) = call("set")

        override fun deletePassword(
            service: String,
            account: String,
        ) = call("delete")

        override fun close() {
            closed++
        }
    }

    private companion object {
        const val SERVICE = "RunningCoachTest"

        // Keyring only exposes factories that pick a real OS backend, so the stub goes through its private constructor.
        fun keyringOn(backend: KeyringBackend): Keyring =
            Keyring::class.java
                .getDeclaredConstructor(KeyringBackend::class.java)
                .apply { isAccessible = true }
                .newInstance(backend)
    }
}
