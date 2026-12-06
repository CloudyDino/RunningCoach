package com.runningcoach.data

import kotlinx.datetime.LocalDate
import org.kotlincrypto.hash.md.MD5
import kotlin.uuid.Uuid

internal actual fun legacyAwayPeriodId(seed: String): String {
    val bytes = MD5().digest(seed.encodeToByteArray())
    bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x30).toByte()
    bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
    val hex = bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}"
}

internal actual fun newAwayPeriodId(): String = Uuid.random().toString()

internal actual fun isValidStoredDate(date: String): Boolean =
    try {
        LocalDate.parse(date)
        true
    } catch (e: IllegalArgumentException) {
        false
    }
