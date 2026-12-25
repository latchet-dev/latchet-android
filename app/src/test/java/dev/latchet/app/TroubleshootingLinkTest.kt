package dev.latchet.app

import org.junit.Assert.assertEquals
import org.junit.Test

class TroubleshootingLinkTest {
    @Test fun plainErrorCodeLinksToOwnAnchor() {
        assertEquals(
            "https://docs.latchet.dev/troubleshooting#node_removed",
            troubleshootingUrl("node_removed"),
        )
        assertEquals(
            "https://docs.latchet.dev/troubleshooting#version_unsupported",
            troubleshootingUrl("version_unsupported"),
        )
    }

    @Test fun groupedJoinSecretCodesLinkToSharedHeadings() {
        assertEquals(
            "https://docs.latchet.dev/troubleshooting#join_secret_invalid-invalid_join_token",
            troubleshootingUrl("join_secret_invalid"),
        )
        assertEquals(
            "https://docs.latchet.dev/troubleshooting#join_secret_invalid-invalid_join_token",
            troubleshootingUrl("invalid_join_token"),
        )
        assertEquals(
            "https://docs.latchet.dev/troubleshooting#join_secret_expired-join_secret_revoked-join_secret_exhausted",
            troubleshootingUrl("join_secret_expired"),
        )
        assertEquals(
            "https://docs.latchet.dev/troubleshooting#join_secret_expired-join_secret_revoked-join_secret_exhausted",
            troubleshootingUrl("join_secret_revoked"),
        )
        assertEquals(
            "https://docs.latchet.dev/troubleshooting#join_secret_expired-join_secret_revoked-join_secret_exhausted",
            troubleshootingUrl("join_secret_exhausted"),
        )
    }

    @Test fun missingOrBlankCodeFallsBackToTroubleshootingIndex() {
        assertEquals("https://docs.latchet.dev/troubleshooting", troubleshootingUrl(null))
        assertEquals("https://docs.latchet.dev/troubleshooting", troubleshootingUrl(""))
        assertEquals("https://docs.latchet.dev/troubleshooting", troubleshootingUrl("   "))
    }

    @Test fun statusUrlPointsToHostedStatusPage() {
        assertEquals("https://status.latchet.dev", STATUS_URL)
    }
}
