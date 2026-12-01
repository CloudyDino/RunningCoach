package com.runningcoach

import androidx.compose.material3.Text
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application

/** Launches the RunningCoach desktop window. */
fun main() =
    application {
        Window(onCloseRequest = ::exitApplication, title = "RunningCoach") {
            Text("RunningCoach")
        }
    }
