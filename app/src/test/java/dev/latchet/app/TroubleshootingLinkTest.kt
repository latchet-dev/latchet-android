package dev.latchet.app

import org.junit.Assert.assertEquals
import org.junit.Test

class TroubleshootingLinkTest {
    private val enBase = "https://docs.latchet.dev/troubleshooting"
    private val zhBase = "https://docs.latchet.dev/zh/troubleshooting"

    @Test fun plainErrorCodeLinksToOwnAnchor() {
        assertEquals(
            "https://docs.latchet.dev/troubleshooting#node_removed",
            troubleshootingUrl(enBase, "node_removed"),
        )
        assertEquals(
            "https://docs.latchet.dev/troubleshooting#version_unsupported",
            troubleshootingUrl(enBase, "version_unsupported"),
        )
    }

    @Test fun groupedJoinSecretCodesLinkToSharedHeadings() {
        assertEquals(
            "https://docs.latchet.dev/troubleshooting#join_secret_invalid-invalid_join_token",
            troubleshootingUrl(enBase, "join_secret_invalid"),
        )
        assertEquals(
            "https://docs.latchet.dev/troubleshooting#join_secret_invalid-invalid_join_token",
            troubleshootingUrl(enBase, "invalid_join_token"),
        )
        assertEquals(
            "https://docs.latchet.dev/troubleshooting#join_secret_expired-join_secret_revoked-join_secret_exhausted",
            troubleshootingUrl(enBase, "join_secret_expired"),
        )
        assertEquals(
            "https://docs.latchet.dev/troubleshooting#join_secret_expired-join_secret_revoked-join_secret_exhausted",
            troubleshootingUrl(enBase, "join_secret_revoked"),
        )
        assertEquals(
            "https://docs.latchet.dev/troubleshooting#join_secret_expired-join_secret_revoked-join_secret_exhausted",
            troubleshootingUrl(enBase, "join_secret_exhausted"),
        )
    }

    @Test fun missingOrBlankCodeFallsBackToTroubleshootingIndex() {
        assertEquals(enBase, troubleshootingUrl(enBase, null))
        assertEquals(enBase, troubleshootingUrl(enBase, ""))
        assertEquals(enBase, troubleshootingUrl(enBase, "   "))
    }

    @Test fun localizedBaseUrlPreservesAnchors() {
        assertEquals(
            "https://docs.latchet.dev/zh/troubleshooting#node_removed",
            troubleshootingUrl(zhBase, "node_removed"),
        )
        assertEquals(
            "https://docs.latchet.dev/zh/troubleshooting#join_secret_invalid-invalid_join_token",
            troubleshootingUrl(zhBase, "join_secret_invalid"),
        )
        assertEquals(zhBase, troubleshootingUrl(zhBase, null))
    }
}
