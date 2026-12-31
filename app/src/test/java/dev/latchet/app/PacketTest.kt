package dev.latchet.app

import org.junit.Assert.assertEquals
import org.junit.Test

class PacketTest {
    @Test fun retryBackoffStartsAtOneMsDoublesToCapAndResets() {
        var delay = 0
        val sequence = mutableListOf<Int>()
        repeat(8) {
            delay = nextRetryDelayMs(delay)
            sequence.add(delay)
        }
        assertEquals(listOf(1, 2, 4, 8, 16, 32, 64, 64), sequence)

        // Reset after a successful input restarts the sequence at 1 ms.
        delay = 0
        assertEquals(INITIAL_RETRY_MS, nextRetryDelayMs(delay))
    }

    @Test fun pumpPollTimeoutUsesLimitOrIndefiniteWhenNotWaiting() {
        assertEquals(-1, pumpPollTimeoutMs(waiting = 0, retryDelayMs = 0, leftMs = null))
        assertEquals(250, pumpPollTimeoutMs(waiting = 0, retryDelayMs = 0, leftMs = 250L))
        assertEquals(Int.MAX_VALUE, pumpPollTimeoutMs(waiting = 0, retryDelayMs = 0, leftMs = Long.MAX_VALUE))
    }

    @Test fun pumpPollTimeoutUsesBackoffAndClampsToRemainingLimit() {
        assertEquals(1, pumpPollTimeoutMs(waiting = 64, retryDelayMs = 1, leftMs = null))
        assertEquals(32, pumpPollTimeoutMs(waiting = 64, retryDelayMs = 32, leftMs = null))
        assertEquals(64, pumpPollTimeoutMs(waiting = 64, retryDelayMs = 64, leftMs = 500L))
        assertEquals(10, pumpPollTimeoutMs(waiting = 64, retryDelayMs = 32, leftMs = 10L))
        assertEquals(1, pumpPollTimeoutMs(waiting = 64, retryDelayMs = 64, leftMs = 1L))
    }
}
