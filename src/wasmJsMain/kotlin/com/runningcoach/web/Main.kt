package com.runningcoach.web

import com.runningcoach.web.preview.showUiPreview

/** Whether the page is the development-only UI preview (`preview.html`), rather than the placeholder index page. */
private fun previewRequested(): Boolean = js("document.body.dataset.runningcoach === 'preview'")

fun main() {
    initializeTimeZones()
    if (previewRequested()) {
        showUiPreview(PREVIEW_CONTAINER_ID)
    } else {
        println("RunningCoach web is under development.")
    }
}

/** The element `preview.html` gives the preview to draw in. */
private const val PREVIEW_CONTAINER_ID = "preview"
