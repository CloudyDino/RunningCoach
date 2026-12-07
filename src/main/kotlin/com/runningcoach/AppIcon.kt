package com.runningcoach

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.painter.Painter
import com.runningcoach.resources.Res
import com.runningcoach.resources.app_icon
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.painterResource
import java.io.ByteArrayInputStream
import java.io.InputStream

/** The window icon, the shared `app_icon.svg`. */
@Composable
internal fun appIconPainter(): Painter = painterResource(Res.drawable.app_icon)

/** The 512 px dock and taskbar copy of the icon, as a PNG stream. */
internal fun appIconPng(): InputStream = ByteArrayInputStream(runBlocking { Res.readBytes("files/app_icon.png") })
