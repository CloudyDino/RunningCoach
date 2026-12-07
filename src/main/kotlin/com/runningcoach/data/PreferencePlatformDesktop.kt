package com.runningcoach.data

import java.util.UUID

internal actual fun nameBasedUuid(seed: String): String = UUID.nameUUIDFromBytes(seed.toByteArray()).toString()

internal actual fun newAwayPeriodId(): String = UUID.randomUUID().toString()
