package com.runningcoach.ui.theme

import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.FontResource
import org.jetbrains.compose.resources.getFontResourceBytes
import org.jetbrains.compose.resources.getSystemResourceEnvironment

/** Desktop reads resources from the classpath, so a blocking read is as cheap as the old classloader one. */
@OptIn(ExperimentalResourceApi::class)
internal actual fun bundledFontBytes(resource: FontResource): ByteArray =
    runBlocking { getFontResourceBytes(getSystemResourceEnvironment(), resource) }
