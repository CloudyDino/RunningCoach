package com.runningcoach.oauth

private fun randomValues(size: Int): JsAny = js("globalThis.crypto.getRandomValues(new Uint8Array(size))")

private fun byteAt(
    array: JsAny,
    index: Int,
): Int = js("array[index]")

/** Web Crypto's `getRandomValues`; it throws where the browser offers none, so sign-in fails instead of weakening. */
internal actual fun secureRandomBytes(size: Int): ByteArray {
    val values = randomValues(size)
    return ByteArray(size) { byteAt(values, it).toByte() }
}
