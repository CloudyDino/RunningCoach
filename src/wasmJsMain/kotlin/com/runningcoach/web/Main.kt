package com.runningcoach.web

fun main() {
    startupRefusal()?.let {
        showRefusal(it)
        return
    }
    initializeTimeZones()
    println("RunningCoach web is under development.")
}
