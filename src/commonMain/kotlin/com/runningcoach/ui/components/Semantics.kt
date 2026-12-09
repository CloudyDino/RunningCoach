package com.runningcoach.ui.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics

/**
 * Marks a page, card, section or sheet title as a heading, so assistive technology can list and jump between them. The
 * browser's mirror of the semantics gives it `role="heading"`, level 2 by default, under the page's own level-one heading.
 */
fun Modifier.asHeading(): Modifier = semantics { heading() }

/** The accessible name of a loading line or busy spinner, which shows no text of its own. */
const val LOADING = "Loading"
