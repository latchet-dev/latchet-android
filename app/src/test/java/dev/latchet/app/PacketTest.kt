package dev.latchet.app

import org.junit.Assert.assertEquals
import org.junit.Test

class PacketTest {
    @Test fun aNameThatCannotBeLookedUpIsAnswered() {
        val query = byteArrayOf(0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 1, 97, 0, 0, 1, 0, 1)
        val header = ByteArray(28).apply { this[0] = 0x45 }
        val asked = header + byteArrayOf(12, 34) + query.copyOfRange(2, query.size)
        val packet = udpReply(asked, udpFailure(query))
        assertEquals(asked.size, packet.size)
        assertEquals(packet.size, packet[3].toInt())
        assertEquals(packet.size - 20, packet[25].toInt())
        val answer = packet.copyOfRange(28, packet.size)
        assertEquals(listOf<Byte>(12, 34), answer.take(2)) // the app's own ID
        assertEquals(0x80, answer[2].toInt() and 0x80) // a response
        assertEquals(2, answer[3].toInt() and 15) // server failure
        assertEquals(query.drop(4), answer.drop(4))
    }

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
