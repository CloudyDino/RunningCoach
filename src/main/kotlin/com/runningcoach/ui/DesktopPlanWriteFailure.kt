package com.runningcoach.ui

import java.io.IOException

internal actual fun platformPlanWriteFailure(error: Exception): Boolean = error is IOException
