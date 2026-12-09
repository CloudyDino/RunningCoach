package com.runningcoach.ui.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics

/**
 * Marks a page, card, section or sheet title as a heading, so assistive technology can list and jump between them. The
 * browser's mirror of the semantics gives it `role="heading"`, level 2 by default, under the page's own level-one heading.
 */
fun Modifier.asHeading(): Modifier = semantics { heading() }

private val ActivationKeys = setOf(Key.Enter, Key.NumPadEnter, Key.Spacebar)

/** Whether [event] activates a control from the keyboard: Enter, the keypad's Enter or Space going down. */
internal fun activates(event: KeyEvent): Boolean = event.type == KeyEventType.KeyDown && event.key in ActivationKeys

/** Whether [event] is an activating key ([activates]) coming back up. */
internal fun releases(event: KeyEvent): Boolean = event.type == KeyEventType.KeyUp && event.key in ActivationKeys

/** The accessible name of a loading line or busy spinner, which shows no text of its own. */
const val LOADING = "Loading"
