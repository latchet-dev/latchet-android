package dev.latchet.app

import dev.latchet.PowerMode
import org.junit.Assert.*
import org.junit.Test


class StateTest {
    @Test fun modelBecomesADnsLabel() {
        assertEquals("pixel-9-pro", deviceName(" Pixel 9 (Pro) "))
        assertEquals("android", deviceName("手机"))
        assertEquals("a".repeat(62), deviceName("a".repeat(62) + " Pro"))
    }

    @Test fun reconnectKeepsTheSwitchOnUntilTheNodeStops() {
        assertFalse(Screen().active)
        assertEquals(Phase.CONNECTED, phase("registered"))
        val retry = Screen(phase("reconnecting"))
        assertEquals(Phase.CONNECTING, retry.phase)
        assertTrue(retry.active)
        assertFalse(Screen(phase("failed")).active)
        assertFalse(Screen(phase("stopped")).active)
    }

    @Test fun aNetworkWithoutAPanelNameIsCalledByItsSuffix() {
        assertEquals("Studio", networkLabel(Screen(network = "Studio", suffix = "studio-2"), null, null))
        assertEquals("Studio", networkLabel(Screen(suffix = "studio-2"), "Studio", "studio-2"))
        assertEquals("studio-2", networkLabel(Screen(suffix = "studio-2"), null, null))
        assertEquals("studio-2", networkLabel(Screen(), null, "studio-2"))
        assertEquals("", networkLabel(Screen(), null, null))
    }

    @Test fun oversizedDnsReplyInvitesTcpRetryWithOriginalQuestion() {
        val query = byteArrayOf(12, 34, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 2, 0, 1)
        val reply = udpAnswer(query, ByteArray(1600))
        assertArrayEquals(query.copyOfRange(0, 2), reply.copyOfRange(0, 2))
        assertEquals(0x82, reply[2].toInt() and 0x82)
        assertArrayEquals(query.copyOfRange(4, query.size), reply.copyOfRange(4, reply.size))
    }

    @Test fun privateTargetsCannotWidenToAnInternetRoute() {
        fun allows(a: Int, b: Int, bits: Int) = privateRoute(byteArrayOf(a.toByte(), b.toByte(), 0, 0), bits)
        assertTrue(allows(172, 16, 12))
        assertTrue(allows(192, 168, 24))
        assertFalse(allows(172, 16, 11))
        assertFalse(allows(0, 0, 0))
        assertFalse(allows(8, 8, 32))
    }

    @Test fun powerModeIsForegroundOnlyWhenUiIsVisibleAndScreenIsInteractive() {
        assertEquals(PowerMode.FOREGROUND, powerMode(uiVisible = true, screenInteractive = true))
        assertEquals(PowerMode.BACKGROUND, powerMode(uiVisible = true, screenInteractive = false))
        assertEquals(PowerMode.BACKGROUND, powerMode(uiVisible = false, screenInteractive = true))
        assertEquals(PowerMode.BACKGROUND, powerMode(uiVisible = false, screenInteractive = false))
        for (uiVisible in listOf(false, true)) {
            for (screenInteractive in listOf(false, true)) {
                assertNotEquals(PowerMode.SILENT, powerMode(uiVisible, screenInteractive))
            }
        }
    }

    @Test fun pollingBacksOffOutsideForeground() {
        assertEquals(3_000L, pollIntervalMs(PowerMode.FOREGROUND))
        assertEquals(60_000L, pollIntervalMs(PowerMode.BACKGROUND))
        assertEquals(60_000L, pollIntervalMs(PowerMode.SILENT))
    }
}
