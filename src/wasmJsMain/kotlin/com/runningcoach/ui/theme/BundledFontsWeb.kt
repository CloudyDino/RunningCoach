package com.runningcoach.ui.theme

import com.runningcoach.resources.Res
import com.runningcoach.resources.allFontResources
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.FontResource
import org.jetbrains.compose.resources.getFontResourceBytes
import org.jetbrains.compose.resources.getSystemResourceEnvironment

private val loadedFonts = mutableMapOf<FontResource, ByteArray>()

/** Fetches every bundled font; call before the first frame, since the browser can only read resources asynchronously. */
@OptIn(ExperimentalResourceApi::class)
suspend fun preloadBundledFonts() {
    val environment = getSystemResourceEnvironment()
    Res.allFontResources.values.forEach { loadedFonts[it] = getFontResourceBytes(environment, it) }
}

internal actual fun bundledFontBytes(resource: FontResource): ByteArray =
    checkNotNull(loadedFonts[resource]) { "Bundled font $resource read before preloadBundledFonts()" }
