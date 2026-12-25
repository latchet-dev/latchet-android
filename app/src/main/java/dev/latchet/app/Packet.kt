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
    external fun config(node: Node): String
    /** False while the queue is full; offer the same packet again. */
    external fun input(handle: Long, bytes: ByteBuffer, length: Int): Boolean
    external fun detach(handle: Long)
}

// Only the stack's own REFUSED replies may leave the network. Reuse its
// normalized question, never an application's original DNS packet.
internal fun refused(packet: ByteArray, size: Int, resolver: ByteArray): Boolean =
    size >= 40 && packet[0].toInt() == 0x45 && packet[9].toInt() == 17 &&
        resolver.indices.all { packet[12 + it] == resolver[it] } &&
        packet[20].toInt() == 0 && packet[21].toInt() == 53 &&
        packet[30].toInt() and 0x80 != 0 && packet[31].toInt() and 15 == 5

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

internal const val MAX_FAST_RETRIES = 5
private const val MAX_OUTBOUND_BURST = 16

internal fun retryBackoffNanos(attempt: Int): Long = when (attempt) {
    0 -> 0L
    1 -> 50_000L
    2 -> 100_000L
    3 -> 250_000L
    4 -> 500_000L
    else -> -1L
}

/** Carries packets until [wake] is closed or written to. True when it was written to. */
internal fun pump(tun: FileDescriptor, replies: FileDescriptor, wake: FileDescriptor,
                  handle: Long, dns: ByteArray, mtu: Int): Boolean {
    val poll = arrayOf(tun, replies, wake).map {
        StructPollfd().apply { fd = it; events = OsConstants.POLLIN.toShort() }
    }.toTypedArray()
    val outbound = ByteBuffer.allocateDirect(mtu)
    val inbound = ByteArray(mtu)
    val forwarder = Forwarder(tun)
    // A packet the library had no room for. The tun is not read again until
    // it is taken, so the system holds the rest instead of losing it.
    var waiting = 0
    var retries = 0
    try {
        while (true) {
            val backoff = if (waiting == 0) -1L else retryBackoffNanos(retries)
            poll[0].events = if (waiting == 0) OsConstants.POLLIN.toShort() else 0
            val timeout = when {
                waiting == 0 -> -1
                backoff < 0L -> 1
                else -> 0
            }
            val ready = try {
                Os.poll(poll, timeout)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue
                throw e
            }
            if (poll[2].revents.toInt() != 0) return Os.read(wake, ByteArray(16), 0, 16) > 0
            if (poll[1].revents.toInt() != 0) {
                val count = try {
                    Os.read(replies, inbound, 0, mtu)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) 0 else throw e
                }
                if (count > 0 && refused(inbound, count, dns)) {
                    forwarder.resolve(inbound.copyOf(count))
                }
            }
            if (waiting > 0) {
                if (ready == 0 && backoff >= 0L) {
                    if (backoff == 0L) Thread.yield() else LockSupport.parkNanos(backoff)
                }
                if (Packet.input(handle, outbound, waiting)) {
                    waiting = 0
                    retries = 0
                } else if (retries < MAX_FAST_RETRIES) {
                    retries++
                }
            } else if (poll[0].revents.toInt() != 0) {
                var burst = 0
                while (burst < MAX_OUTBOUND_BURST) {
                    outbound.clear()
                    val count = try {
                        Os.read(tun, outbound)
                    } catch (e: ErrnoException) {
                        if (e.errno == OsConstants.EAGAIN) break
                        if (e.errno == OsConstants.EINTR) continue
                        throw e
                    }
                    if (count <= 0) break
                    if (!Packet.input(handle, outbound, count)) {
                        waiting = count
                        retries = 0
                        break
                    }
                    burst++
                }
            }
        }
    } finally {
        forwarder.close()
    }
}
