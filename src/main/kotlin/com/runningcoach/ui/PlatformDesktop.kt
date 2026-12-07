package com.runningcoach.ui

actual val isMac: Boolean = System.getProperty("os.name").orEmpty().startsWith("Mac")
