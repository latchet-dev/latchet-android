package dev.latchet.app

import android.net.DnsResolver
import android.os.ParcelFileDescriptor
import android.system.*
import dev.latchet.Node
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.concurrent.Semaphore
import java.util.concurrent.locks.LockSupport

internal object Packet {
    external fun attach(node: Node, fd: Int): Long
    external fun setTarget(handle: Long, tunFd: Int, dns: ByteArray?)
    external fun setExit(handle: Long, key: String?): Boolean
    external fun config(node: Node): String
    external fun bindOutbound(handle: Long, bytes: ByteBuffer?)
    /** False while the queue is full; offer the same packet again. */
    external fun input(handle: Long, length: Int): Boolean
    external fun detach(handle: Long)
}

// The stack emits a single question without EDNS. Signal TCP retry instead
// of emitting a fragmented or overlong UDP answer.
internal fun udpAnswer(question: ByteArray, answer: ByteArray): ByteArray {
    if (answer.size <= 512) return answer
    return question.copyOf().apply {
        this[2] = 0x83.toByte() // response, truncated, recursion desired
        this[3] = 0x80.toByte()
    }
}

private class Forwarder(private val tun: FileDescriptor) {
    private val slots = Semaphore(32)
    private var closed = false

    @Synchronized fun close() { closed = true }

    fun resolve(reply: ByteArray) {
        if (!slots.tryAcquire()) return
        val query = reply.copyOfRange(28, reply.size)
        query[2] = 1
        query[3] = 0
        // This app is excluded from the VPN. Android uses the phone's current
        // resolver, including its Private DNS configuration.
        DnsResolver.getInstance().rawQuery(null, query, DnsResolver.FLAG_EMPTY, Runnable::run, null,
            object : DnsResolver.Callback<ByteArray> {
                override fun onError(error: DnsResolver.DnsException) { slots.release() }
                override fun onAnswer(answer: ByteArray, rcode: Int) {
                    slots.release()
                    if (answer.size < 12) return
                    val payload = udpAnswer(query, answer)
                    val out = reply.copyOf(28 + payload.size)
                    payload.copyInto(out, 30, 2)
                    val ip = ByteBuffer.wrap(out)
                    ip.putShort(2, out.size.toShort())
                    ip.putShort(24, (out.size - 20).toShort())
                    ip.putShort(26, 0) // UDP checksum is optional for IPv4.
                    ip.putShort(10, 0)
                    var sum = (0 until 20 step 2).sumOf { ip.getShort(it).toInt() and 65535 }
                    while (sum > 65535) sum = (sum and 65535) + (sum ushr 16)
                    ip.putShort(10, sum.inv().toShort())
                    synchronized(this@Forwarder) {
                        if (!closed) writePacket(tun, out, out.size)
                    }
                }
            })
    }
}

private fun writePacket(fd: FileDescriptor, data: ByteArray, length: Int) {
    try {
        Os.write(fd, data, 0, length)
    } catch (e: ErrnoException) {
        if (e.errno != OsConstants.EAGAIN) throw e
    }
}

internal const val MAX_TUN_BURST = 64
internal const val SHORT_RETRY_LIMIT = 2
internal const val SHORT_RETRY_NANOS = 100_000L
internal const val INITIAL_BACKOFF_MS = 1
internal const val MAX_BACKOFF_MS = 16

internal const val POLL_TUN = 1
internal const val POLL_REPLIES = 2
internal const val POLL_WAKE = 4

internal const val TUN_READ_EAGAIN = -1
internal const val TUN_READ_EINTR = -2

internal interface PumpIo {
    fun bindOutbound(buffer: ByteBuffer?)
    fun poll(watchTun: Boolean, timeoutMs: Int): Int
    fun readWake(): Boolean
    fun readReply()
    fun readTun(outbound: ByteBuffer): Int
    fun input(length: Int): Boolean
    fun parkNanos(nanos: Long)
    fun close()
}

private class AndroidPumpIo(
    private val tun: FileDescriptor,
    private val replies: FileDescriptor,
    private val wake: FileDescriptor,
    private val handle: Long,
    private val mtu: Int,
) : PumpIo {
    private val poll = arrayOf(tun, replies, wake).map {
        StructPollfd().apply { fd = it; events = OsConstants.POLLIN.toShort() }
    }.toTypedArray()
    private val inbound = ByteArray(mtu)
    private val wakeBuf = ByteArray(16)
    private val forwarder = Forwarder(tun)

    override fun bindOutbound(buffer: ByteBuffer?) {
        Packet.bindOutbound(handle, buffer)
    }

    override fun poll(watchTun: Boolean, timeoutMs: Int): Int {
        poll[0].events = if (watchTun) OsConstants.POLLIN.toShort() else 0
        Os.poll(poll, timeoutMs)
        var ready = 0
        if (poll[0].revents.toInt() != 0) ready = ready or POLL_TUN
        if (poll[1].revents.toInt() != 0) ready = ready or POLL_REPLIES
        if (poll[2].revents.toInt() != 0) ready = ready or POLL_WAKE
        return ready
    }

    override fun readWake(): Boolean = Os.read(wake, wakeBuf, 0, wakeBuf.size) > 0

    override fun readReply() {
        val count = Os.read(replies, inbound, 0, mtu)
        check(count > 0)
        forwarder.resolve(inbound.copyOf(count))
    }

    override fun readTun(outbound: ByteBuffer): Int {
        outbound.clear()
        return try {
            Os.read(tun, outbound)
        } catch (e: ErrnoException) {
            when (e.errno) {
                OsConstants.EAGAIN -> TUN_READ_EAGAIN
                OsConstants.EINTR -> TUN_READ_EINTR
                else -> throw e
            }
        }
    }

    override fun input(length: Int): Boolean = Packet.input(handle, length)

    override fun parkNanos(nanos: Long) {
        LockSupport.parkNanos(nanos)
    }

    override fun close() {
        forwarder.close()
    }
}

/** Carries packets until [wake] is closed or written to. True when it was written to. */
internal fun pump(tun: FileDescriptor, replies: FileDescriptor, wake: FileDescriptor,
                  handle: Long, mtu: Int): Boolean =
    pumpLoop(ByteBuffer.allocateDirect(mtu), AndroidPumpIo(tun, replies, wake, handle, mtu))

internal fun pumpLoop(outbound: ByteBuffer, io: PumpIo): Boolean {
    // A packet the library had no room for. The tun is not read again until
    // it is taken, so the system holds the rest instead of losing it.
    var waiting = 0
    var backoffMs = INITIAL_BACKOFF_MS
    io.bindOutbound(outbound)
    try {
        while (true) {
            val ready = io.poll(watchTun = waiting == 0, timeoutMs = if (waiting == 0) -1 else backoffMs)
            if (ready and POLL_WAKE != 0) return io.readWake()
            if (ready and POLL_REPLIES != 0) io.readReply()

            var drainTun = false
            if (waiting > 0) {
                if (io.input(waiting)) {
                    waiting = 0
                    backoffMs = INITIAL_BACKOFF_MS
                    drainTun = true
                } else {
                    backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                }
            } else if (ready and POLL_TUN != 0) {
                drainTun = true
            }

            if (drainTun) {
                for (burst in 0 until MAX_TUN_BURST) {
                    val count = io.readTun(outbound)
                    if (count == TUN_READ_EAGAIN || count == TUN_READ_EINTR) break
                    check(count > 0)
                    waiting = count
                    if (io.input(waiting)) {
                        waiting = 0
                        backoffMs = INITIAL_BACKOFF_MS
                        continue
                    }
                    // Queue is full: try a couple of short parks before falling back to Os.poll backoff,
                    // confirming first that neither wake nor replies is pending.
                    var interrupted = false
                    for (attempt in 0 until SHORT_RETRY_LIMIT) {
                        val pending = io.poll(watchTun = false, timeoutMs = 0)
                        if (pending and POLL_WAKE != 0) return io.readWake()
                        if (pending and POLL_REPLIES != 0) {
                            io.readReply()
                            interrupted = true
                            break
                        }
                        io.parkNanos(SHORT_RETRY_NANOS)
                        if (io.input(waiting)) {
                            waiting = 0
                            backoffMs = INITIAL_BACKOFF_MS
                            break
                        }
                    }
                    if (waiting > 0 || interrupted) break
                }
            }
        }
    } finally {
        try {
            io.bindOutbound(null)
        } finally {
            io.close()
        }
    }
}
