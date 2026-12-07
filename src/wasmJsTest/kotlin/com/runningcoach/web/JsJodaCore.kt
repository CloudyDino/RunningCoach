@file:JsModule("@js-joda/core")

package com.runningcoach.web

internal external object ZoneRulesProvider {
    fun getTzdbData(): TzdbData
}

internal external interface TzdbData : JsAny {
    val version: String
}
