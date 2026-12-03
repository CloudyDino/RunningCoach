package com.runningcoach.ui

import com.runningcoach.data.ConnectionStatus
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class ConnectionFooterTest {
    @Test
    fun `§0f AC 125 the footer names the last request's outcome`() {
        assertEquals("Connected to intervals.icu", connectionText(ConnectionStatus.CONNECTED))
        assertEquals("Reconnecting…", connectionText(ConnectionStatus.RECONNECTING))
        assertEquals("Offline", connectionText(ConnectionStatus.OFFLINE))
        assertEquals("Connecting to intervals.icu…", connectionText(ConnectionStatus.UNKNOWN))
    }
}
