package dev.latchet.app

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class PacketPumpTest {
    private data class PollCall(val watchTun: Boolean, val timeoutMs: Int)

    private class FakePumpIo(
        private val onPoll: (watchTun: Boolean, timeoutMs: Int) -> Int,
        private val onReadWake: () -> Boolean = { true },
        private val onReadReply: () -> Unit = {},
        private val onReadTun: (ByteBuffer) -> Int = { TUN_READ_EAGAIN },
        private val onInput: (ByteBuffer, Int) -> Boolean = { _, _ -> true },
    ) : PumpIo {
        var boundBuffer: ByteBuffer? = null
        val bindHistory = mutableListOf<ByteBuffer?>()
        val pollCalls = mutableListOf<PollCall>()
        val parkCalls = mutableListOf<Long>()
        var replyCount = 0
        var tunReads = 0
        var closed = false

        override fun bindOutbound(buffer: ByteBuffer?) {
            boundBuffer = buffer
            bindHistory += buffer
        }

        override fun poll(watchTun: Boolean, timeoutMs: Int): Int {
            pollCalls += PollCall(watchTun, timeoutMs)
            return onPoll(watchTun, timeoutMs)
        }

        override fun readWake(): Boolean = onReadWake()

        override fun readReply() {
            replyCount++
            onReadReply()
        }

        override fun readTun(outbound: ByteBuffer): Int {
            tunReads++
            outbound.clear()
            return onReadTun(outbound)
        }

        override fun input(length: Int): Boolean {
            val buf = checkNotNull(boundBuffer) { "outbound buffer must be bound before input()" }
            return onInput(buf, length)
        }

        override fun parkNanos(nanos: Long) {
            parkCalls += nanos
        }

        override fun close() {
            closed = true
        }
    }

    private fun writePacketId(buf: ByteBuffer, id: Int, size: Int = 64): Int {
        buf.clear()
        buf.putInt(id)
        for (i in 4 until size) buf.put((id and 0xff).toByte())
        return size
    }

    private fun readPacketId(buf: ByteBuffer): Int = buf.getInt(0)

    @Test fun bindsOutboundOnceAndUnbindsOnExitAndFailure() {
        val outbound = ByteBuffer.allocateDirect(1500)
        val okIo = FakePumpIo(
            onPoll = { _, _ -> POLL_WAKE },
            onReadWake = { true },
        )
        assertTrue(pumpLoop(outbound, okIo))
        assertEquals(listOf<ByteBuffer?>(outbound, null), okIo.bindHistory)
        assertTrue(okIo.closed)

        val failingIo = FakePumpIo(
            onPoll = { _, _ -> POLL_TUN },
            onReadTun = { throw RuntimeException("unexpected tun error") },
        )
        try {
            pumpLoop(outbound, failingIo)
            fail("expected exception to propagate")
        } catch (e: RuntimeException) {
            assertEquals("unexpected tun error", e.message)
        }
        assertEquals(listOf<ByteBuffer?>(outbound, null), failingIo.bindHistory)
        assertTrue(failingIo.closed)
    }

    @Test fun drainsTunBurstUntilEagainInSinglePoll() {
        val outbound = ByteBuffer.allocateDirect(1500)
        val pending = ArrayDeque((1..20).toList())
        val delivered = mutableListOf<Int>()
        val io = FakePumpIo(
            onPoll = { watchTun, timeoutMs ->
                assertTrue(watchTun)
                assertEquals(-1, timeoutMs)
                if (pending.isNotEmpty()) POLL_TUN else POLL_WAKE
            },
            onReadWake = { false },
            onReadTun = { buf ->
                val next = pending.removeFirstOrNull() ?: return@FakePumpIo TUN_READ_EAGAIN
                writePacketId(buf, next)
            },
            onInput = { buf, len ->
                assertEquals(64, len)
                delivered += readPacketId(buf)
                true
            },
        )

        assertFalse(pumpLoop(outbound, io))
        assertEquals((1..20).toList(), delivered)
        // 1 poll to drain all 20 packets until EAGAIN, plus 1 poll to observe wake.
        assertEquals(2, io.pollCalls.size)
        assertEquals(21, io.tunReads)
        assertTrue(io.parkCalls.isEmpty())
    }

    @Test fun capsTunBurstAtMaxTunBurstSoWakeAndRepliesAreNotStarved() {
        val outbound = ByteBuffer.allocateDirect(1500)
        val pending = ArrayDeque((1..100).toList())
        val delivered = mutableListOf<Int>()
        var replyPending = false
        var pollIndex = 0
        val io = FakePumpIo(
            onPoll = { _, _ ->
                pollIndex++
                when {
                    pollIndex == 1 -> POLL_TUN
                    pollIndex == 2 -> {
                        replyPending = true
                        POLL_REPLIES or POLL_TUN
                    }
                    else -> POLL_WAKE
                }
            },
            onReadReply = {
                assertTrue(replyPending)
                replyPending = false
                // Reply must be serviced right after the first 64-packet burst, before packet 65.
                assertEquals(MAX_TUN_BURST, delivered.size)
            },
            onReadTun = { buf ->
                val next = pending.removeFirstOrNull() ?: return@FakePumpIo TUN_READ_EAGAIN
                writePacketId(buf, next)
            },
            onInput = { buf, _ ->
                delivered += readPacketId(buf)
                true
            },
        )

        assertTrue(pumpLoop(outbound, io))
        assertEquals((1..100).toList(), delivered)
        assertEquals(1, io.replyCount)
        assertEquals(3, io.pollCalls.size)
    }

    @Test fun shortRetriesRecoverWithoutOneMsPollSleep() {
        val outbound = ByteBuffer.allocateDirect(1500)
        val pending = ArrayDeque((1..10).toList())
        val delivered = mutableListOf<Int>()
        var rejectsRemaining = 2
        val io = FakePumpIo(
            onPoll = { watchTun, timeoutMs ->
                if (timeoutMs == 0) {
                    assertFalse(watchTun)
                    0
                } else if (pending.isNotEmpty()) {
                    assertTrue(watchTun)
                    assertEquals(-1, timeoutMs)
                    POLL_TUN
                } else {
                    POLL_WAKE
                }
            },
            onReadTun = { buf ->
                val next = pending.removeFirstOrNull() ?: return@FakePumpIo TUN_READ_EAGAIN
                writePacketId(buf, next)
            },
            onInput = { buf, _ ->
                val id = readPacketId(buf)
                if (id == 3 && rejectsRemaining > 0) {
                    rejectsRemaining--
                    false
                } else {
                    delivered += id
                    true
                }
            },
        )

        assertTrue(pumpLoop(outbound, io))
        assertEquals((1..10).toList(), delivered)
        assertEquals(listOf(SHORT_RETRY_NANOS, SHORT_RETRY_NANOS), io.parkCalls)
        // No 1ms+ backoff poll was needed because short retries succeeded.
        assertTrue(io.pollCalls.none { it.timeoutMs > 0 })
        // Two non-blocking poll(0) checks preceded the two short parks.
        assertEquals(2, io.pollCalls.count { it == PollCall(watchTun = false, timeoutMs = 0) })
    }

    @Test fun shortRetryDoesNotStarveWakeOrReplies() {
        val outbound = ByteBuffer.allocateDirect(1500)

        // Sub-case A: wake arrives during poll(0) before parkNanos.
        val wakeIo = FakePumpIo(
            onPoll = { _, timeoutMs -> if (timeoutMs == 0) POLL_WAKE else POLL_TUN },
            onReadWake = { true },
            onReadTun = { buf -> writePacketId(buf, 42) },
            onInput = { _, _ -> false },
        )
        assertTrue(pumpLoop(outbound, wakeIo))
        assertTrue("wake must preempt parkNanos", wakeIo.parkCalls.isEmpty())

        // Sub-case B: reply arrives during poll(0) before parkNanos, and waiting packet is preserved.
        var replySent = false
        var acceptedWaiting = false
        val delivered = mutableListOf<Int>()
        val replyIo = FakePumpIo(
            onPoll = { watchTun, timeoutMs ->
                when {
                    timeoutMs == 0 && !replySent -> {
                        replySent = true
                        POLL_REPLIES
                    }
                    !watchTun && timeoutMs > 0 -> 0
                    acceptedWaiting -> POLL_WAKE
                    else -> POLL_TUN
                }
            },
            onReadTun = { buf ->
                if (delivered.isEmpty() && !replySent) writePacketId(buf, 99) else TUN_READ_EAGAIN
            },
            onInput = { buf, _ ->
                if (!replySent) {
                    false
                } else {
                    delivered += readPacketId(buf)
                    acceptedWaiting = true
                    true
                }
            },
        )
        assertTrue(pumpLoop(outbound, replyIo))
        assertEquals(1, replyIo.replyCount)
        assertTrue("pending reply must preempt parkNanos", replyIo.parkCalls.isEmpty())
        assertEquals(listOf(99), delivered)
        // Only one TUN read for packet 99, plus one EAGAIN read after recovery.
        assertEquals(2, replyIo.tunReads)
    }

    @Test fun backpressureRecoveryContinuesBurstImmediatelyAndResetsBackoff() {
        val outbound = ByteBuffer.allocateDirect(1500)
        val pending = ArrayDeque((1..10).toList())
        val delivered = mutableListOf<Int>()
        // Packet 1 fails initial input + 2 short retries + 2 backoff polls (1ms, 2ms), then succeeds on 4ms poll.
        var pkt1Rejects = 5
        // Packet 6 triggers a second congestion episode to prove backoff reset back to 1ms.
        var pkt6Rejects = 3
        val backoffTimeouts = mutableListOf<Int>()

        val io = FakePumpIo(
            onPoll = { watchTun, timeoutMs ->
                if (!watchTun && timeoutMs > 0) {
                    backoffTimeouts += timeoutMs
                    return@FakePumpIo 0
                }
                if (timeoutMs == 0) return@FakePumpIo 0
                if (pending.isNotEmpty()) POLL_TUN else POLL_WAKE
            },
            onReadTun = { buf ->
                val next = pending.removeFirstOrNull() ?: return@FakePumpIo TUN_READ_EAGAIN
                writePacketId(buf, next)
            },
            onInput = { buf, _ ->
                val id = readPacketId(buf)
                when {
                    id == 1 && pkt1Rejects > 0 -> {
                        pkt1Rejects--
                        false
                    }
                    id == 6 && pkt6Rejects > 0 -> {
                        pkt6Rejects--
                        false
                    }
                    else -> {
                        delivered += id
                        true
                    }
                }
            },
        )

        assertTrue(pumpLoop(outbound, io))
        assertEquals((1..10).toList(), delivered)
        // First congestion: 1ms, 2ms, 4ms (succeeds on 4ms and immediately drains 2..5 and hits 6).
        // Second congestion on packet 6: backoff was reset to 1ms!
        assertEquals(listOf(1, 2, 4, 1), backoffTimeouts)
        // Only 2 blocking POLL_TUN/wake polls: initial wakeup + final wake after EAGAIN.
        assertEquals(2, io.pollCalls.count { it.watchTun })
    }

    @Test fun sustainedCongestionUsesExponentialBackoffCappedAt16MsAndDoesNotStarveReplies() {
        val outbound = ByteBuffer.allocateDirect(1500)
        val backoffPolls = mutableListOf<PollCall>()
        var attempts = 0
        val io = FakePumpIo(
            onPoll = { watchTun, timeoutMs ->
                if (timeoutMs == 0) return@FakePumpIo 0
                if (!watchTun && timeoutMs > 0) {
                    backoffPolls += PollCall(watchTun, timeoutMs)
                    if (backoffPolls.size == 4) return@FakePumpIo POLL_REPLIES
                    if (backoffPolls.size == 8) return@FakePumpIo POLL_WAKE
                    return@FakePumpIo 0
                }
                POLL_TUN
            },
            onReadTun = { buf ->
                writePacketId(buf, 777)
            },
            onInput = { buf, _ ->
                attempts++
                assertEquals(777, readPacketId(buf))
                false
            },
        )

        assertTrue(pumpLoop(outbound, io))
        assertEquals(listOf(1, 2, 4, 8, 16, 16, 16, 16), backoffPolls.map { it.timeoutMs })
        assertTrue(backoffPolls.all { !it.watchTun })
        assertEquals(1, io.replyCount)
        // TUN was never read again while packet 777 stayed waiting.
        assertEquals(1, io.tunReads)
        // Initial + 2 short retries + 7 backoff retries (8th poll returned POLL_WAKE).
        assertEquals(10, attempts)
    }

    @Test fun eintrBreaksBackToPollAndNonPositiveTunReadThrows() {
        val outbound = ByteBuffer.allocateDirect(1500)
        var step = 0
        val delivered = mutableListOf<Int>()
        val eintrIo = FakePumpIo(
            onPoll = { _, _ -> if (step < 3) POLL_TUN else POLL_WAKE },
            onReadTun = { buf ->
                when (step++) {
                    0 -> writePacketId(buf, 1)
                    1 -> TUN_READ_EINTR
                    2 -> writePacketId(buf, 2)
                    else -> TUN_READ_EAGAIN
                }
            },
            onInput = { buf, _ ->
                delivered += readPacketId(buf)
                true
            },
        )
        assertTrue(pumpLoop(outbound, eintrIo))
        assertEquals(listOf(1, 2), delivered)

        val eofIo = FakePumpIo(
            onPoll = { _, _ -> POLL_TUN },
            onReadTun = { 0 },
        )
        try {
            pumpLoop(outbound, eofIo)
            fail("expected IllegalStateException on non-positive TUN read")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertEquals(listOf<ByteBuffer?>(outbound, null), eofIo.bindHistory)
        assertTrue(eofIo.closed)
    }

    @Test fun benchmarkBurstAndAdaptiveBackoffOutperformSinglePacketFixedBackoff() {
        val outbound = ByteBuffer.allocateDirect(1500)

        // 1) Burst efficiency: 256 ready packets should take <= 6 polls (4 bursts of 64 + wake),
        //    whereas single-packet reads take 256+ polls.
        val burstPending = ArrayDeque((1..256).toList())
        var burstDelivered = 0
        val burstIo = FakePumpIo(
            onPoll = { _, _ -> if (burstPending.isNotEmpty()) POLL_TUN else POLL_WAKE },
            onReadTun = { buf ->
                val next = burstPending.removeFirstOrNull() ?: return@FakePumpIo TUN_READ_EAGAIN
                writePacketId(buf, next, size = 1500)
            },
            onInput = { _, _ ->
                burstDelivered++
                true
            },
        )
        assertTrue(pumpLoop(outbound, burstIo))
        assertEquals(256, burstDelivered)
        assertTrue("expected <= 6 polls for 256 packets, got ${burstIo.pollCalls.size}", burstIo.pollCalls.size <= 6)

        // 2) Sustained congestion wakeup reduction: 500 ms of full queue should take <= 36 wakeups
        //    with 1->2->4->8->16 ms exponential backoff, vs 500 wakeups at fixed 1 ms sleep.
        var simulatedCongestionMs = 0
        var backoffWakeups = 0
        val congestionIo = FakePumpIo(
            onPoll = { watchTun, timeoutMs ->
                if (timeoutMs == 0) return@FakePumpIo 0
                if (!watchTun && timeoutMs > 0) {
                    backoffWakeups++
                    simulatedCongestionMs += timeoutMs
                    return@FakePumpIo if (simulatedCongestionMs >= 500) POLL_WAKE else 0
                }
                POLL_TUN
            },
            onReadTun = { buf -> writePacketId(buf, 1, size = 1500) },
            onInput = { _, _ -> false },
        )
        assertTrue(pumpLoop(outbound, congestionIo))
        assertTrue(
            "expected <= 36 wakeups over 500ms congestion, got $backoffWakeups",
            backoffWakeups <= 36,
        )

        // 3) Congested upload throughput: 1024 packets (1.536 MB at 1500 B MTU) into a 64-packet
        //    queue that drains 64 packets every 1 ms should complete in <= 20 ms (> 75 MB/s),
        //    whereas single-packet + 1 ms fixed retry stalls at >= 1000 ms (~1.5 MB/s).
        val uploadTotal = 1024
        var uploadRemaining = uploadTotal
        var queueOccupancy = 0
        var uploaded = 0
        var simulatedUploadMs = 0
        val uploadIo = FakePumpIo(
            onPoll = { watchTun, timeoutMs ->
                if (timeoutMs == 0) return@FakePumpIo 0
                if (!watchTun && timeoutMs > 0) {
                    simulatedUploadMs += timeoutMs
                    queueOccupancy = (queueOccupancy - 64 * timeoutMs).coerceAtLeast(0)
                    return@FakePumpIo 0
                }
                if (uploadRemaining > 0) POLL_TUN else POLL_WAKE
            },
            onReadTun = { buf ->
                if (uploadRemaining <= 0) return@FakePumpIo TUN_READ_EAGAIN
                uploadRemaining--
                writePacketId(buf, uploadTotal - uploadRemaining, size = 1500)
            },
            onInput = { _, _ ->
                if (queueOccupancy >= MAX_TUN_BURST) {
                    false
                } else {
                    queueOccupancy++
                    uploaded++
                    true
                }
            },
        )
        assertTrue(pumpLoop(outbound, uploadIo))
        assertEquals(uploadTotal, uploaded)
        assertTrue(
            "expected <= 20ms simulated time for 1024 congested packets, got ${simulatedUploadMs}ms",
            simulatedUploadMs <= 20,
        )
    }
}
