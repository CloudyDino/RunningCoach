package com.runningcoach.ui

import com.runningcoach.data.ConnectionStatus
import com.runningcoach.ui.theme.DarkExtended
import com.runningcoach.ui.theme.LightExtended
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

    @Test
    fun `§0f AC 125 the footer dot is the success colour when connected, attention while retrying, faint otherwise`() {
        for (colors in listOf(DarkExtended, LightExtended)) {
            assertEquals(colors.success, connectionDotColor(ConnectionStatus.CONNECTED, colors))
            assertEquals(colors.attention, connectionDotColor(ConnectionStatus.RECONNECTING, colors))
            assertEquals(colors.faint, connectionDotColor(ConnectionStatus.OFFLINE, colors))
            assertEquals(colors.faint, connectionDotColor(ConnectionStatus.UNKNOWN, colors))
        }
    }
}
