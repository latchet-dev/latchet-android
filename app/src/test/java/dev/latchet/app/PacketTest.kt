package dev.latchet.app

import org.junit.Assert.*
import org.junit.Test

class PacketTest {
    private val resolver = byteArrayOf(100, 64, 0, 2)

    private fun dnsRefusedPacket(
        size: Int = 40,
        versionIhl: Int = 0x45,
        protocol: Int = 17,
        srcIp: ByteArray = resolver,
        srcPort: Int = 53,
        flagsHigh: Int = 0x81,
        flagsLow: Int = 0x05,
    ): ByteArray {
        val packet = ByteArray(size)
        if (size > 0) packet[0] = versionIhl.toByte()
        if (size > 9) packet[9] = protocol.toByte()
        if (size >= 16) srcIp.copyInto(packet, 12)
        if (size >= 22) {
            packet[20] = (srcPort ushr 8).toByte()
            packet[21] = (srcPort and 0xff).toByte()
        }
        if (size >= 32) {
            packet[30] = flagsHigh.toByte()
            packet[31] = flagsLow.toByte()
        }
        return packet
    }

    @Test fun refusedMatchesIpv4UdpPort53DnsRefusedFromResolver() {
        val exact = dnsRefusedPacket(size = 40)
        assertTrue(refused(exact, exact.size, resolver))

        val larger = dnsRefusedPacket(size = 72, flagsHigh = 0x80, flagsLow = 0xf5)
        assertTrue(refused(larger, larger.size, resolver))
    }

    @Test fun refusedRejectsNonMatchingPackets() {
        val tooShort = dnsRefusedPacket(size = 39)
        assertFalse(refused(tooShort, tooShort.size, resolver))

        assertFalse(refused(dnsRefusedPacket(versionIhl = 0x46), 40, resolver))
        assertFalse(refused(dnsRefusedPacket(versionIhl = 0x60), 40, resolver))
        assertFalse(refused(dnsRefusedPacket(protocol = 6), 40, resolver))
        assertFalse(refused(dnsRefusedPacket(protocol = 1), 40, resolver))

        for (i in 0 until 4) {
            val wrongIp = resolver.copyOf()
            wrongIp[i] = (wrongIp[i].toInt() xor 1).toByte()
            assertFalse("octet $i", refused(dnsRefusedPacket(srcIp = wrongIp), 40, resolver))
        }

        assertFalse(refused(dnsRefusedPacket(srcPort = 54), 40, resolver))
        assertFalse(refused(dnsRefusedPacket(srcPort = 0x0135), 40, resolver))
        assertFalse(refused(dnsRefusedPacket(flagsHigh = 0x01), 40, resolver))
        assertFalse(refused(dnsRefusedPacket(flagsHigh = 0x7f), 40, resolver))

        for (rcode in listOf(0, 1, 2, 3, 4, 6, 15)) {
            assertFalse("rcode $rcode", refused(dnsRefusedPacket(flagsLow = 0x80 or rcode), 40, resolver))
        }
    }

    @Test fun retryBackoffNanosIsBoundedAndFallsBackToPoll() {
        assertEquals(0L, retryBackoffNanos(0))
        var prev = 0L
        for (attempt in 1 until MAX_FAST_RETRIES) {
            val backoff = retryBackoffNanos(attempt)
            assertTrue("attempt $attempt should be positive and increasing", backoff > prev)
            assertTrue("attempt $attempt should stay sub-millisecond", backoff < 1_000_000L)
            prev = backoff
        }
        assertEquals(-1L, retryBackoffNanos(MAX_FAST_RETRIES))
        assertEquals(-1L, retryBackoffNanos(MAX_FAST_RETRIES + 10))
    }
}
