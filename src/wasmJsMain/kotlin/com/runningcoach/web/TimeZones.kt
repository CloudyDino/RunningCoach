package com.runningcoach.web

import kotlin.js.JsModule

@JsModule("@js-joda/timezone")
external object JsJodaTimeZoneModule

internal fun initializeTimeZones() {
    JsJodaTimeZoneModule
}
