package com.runningcoach.ui

private fun navigatorPlatform(): String = js("(navigator.userAgentData && navigator.userAgentData.platform) || navigator.platform || ''")

/** The browser's own platform (`macOS` or `MacIntel` on a Mac): a Mac takes ⌘ for shortcuts, as on desktop. */
actual val isMac: Boolean = navigatorPlatform().startsWith("mac", ignoreCase = true)
