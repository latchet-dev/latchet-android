package dev.latchet.app

import android.net.DnsResolver
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.system.*
import dev.latchet.Node
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.concurrent.Semaphore

internal object Packet {
    external fun attach(node: Node, fd: Int): Long
    external fun config(node: Node): String
    /** False while the queue is full; offer the same packet again. */
    external fun input(handle: Long, bytes: ByteArray, length: Int): Boolean
    external fun setExit(handle: Long, exiting: Boolean)
    external fun detach(handle: Long)
}

// Only the stack's own REFUSED replies may leave the network. Reuse its
// normalized question, never an application's original DNS packet.
internal fun refused(packet: ByteArray, size: Int, resolver: ByteArray): Boolean =
    size >= 40 && packet[0].toInt() == 0x45 && packet[9].toInt() == 17 &&
        resolver.indices.all { packet[12 + it] == resolver[it] } &&
        packet[20].toInt() == 0 && packet[21].toInt() == 53 &&
        packet[30].toInt() and 0x80 != 0 && packet[31].toInt() and 15 == 5

// Never forward refused UDP queries to the host resolver while an exit node is active.
internal fun shouldForwardUdp(packet: ByteArray, size: Int, resolver: ByteArray, exiting: Boolean): Boolean =
    !exiting && refused(packet, size, resolver)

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
    private val inFlight = HashSet<CancellationSignal>()
    private var closed = false

    fun close() {
        val pending = synchronized(this) {
            closed = true
            inFlight.toList().also { inFlight.clear() }
        }
        pending.forEach { it.cancel() }
    }

    fun resolve(reply: ByteArray) {
        if (!slots.tryAcquire()) return
        val signal = CancellationSignal()
        synchronized(this) {
            if (closed) {
                slots.release()
                return
            }
            inFlight.add(signal)
        }
        val query = reply.copyOfRange(28, reply.size)
        query[2] = 1
        query[3] = 0
        // This app is excluded from the VPN. Android uses the phone's current
        // resolver, including its Private DNS configuration.
        try {
            DnsResolver.getInstance().rawQuery(null, query, DnsResolver.FLAG_EMPTY, Runnable::run, signal,
                object : DnsResolver.Callback<ByteArray> {
                    private fun finish(): Boolean = synchronized(this@Forwarder) {
                        val active = inFlight.remove(signal)
                        if (active) slots.release()
                        active && !closed
                    }
                    override fun onError(error: DnsResolver.DnsException) { finish() }
                    override fun onAnswer(answer: ByteArray, rcode: Int) {
                        if (!finish() || answer.size < 12) return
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
        } catch (t: Throwable) {
            synchronized(this) {
                if (inFlight.remove(signal)) slots.release()
            }
            throw t
        }
    }
}

private fun writePacket(fd: FileDescriptor, data: ByteArray, length: Int) {
    try {
        Os.write(fd, data, 0, length)
    } catch (e: ErrnoException) {
        if (e.errno != OsConstants.EAGAIN) throw e
    }
}

/** Carries packets until [wake] is closed or written to. True when it was written to. */
internal fun pump(tun: FileDescriptor, replies: FileDescriptor, wake: FileDescriptor,
                  handle: Long, dns: ByteArray, mtu: Int, exiting: Boolean): Boolean {
    val poll = arrayOf(tun, replies, wake).map {
        StructPollfd().apply { fd = it; events = OsConstants.POLLIN.toShort() }
    }.toTypedArray()
    val outbound = ByteArray(mtu)
    val inbound = ByteArray(mtu)
    val forwarder = Forwarder(tun)
    // A packet the library had no room for. The tun is not read again until
    // it is taken, so the system holds the rest instead of losing it.
    var waiting = 0
    try {
        while (true) {
            poll[0].events = if (waiting == 0) OsConstants.POLLIN.toShort() else 0
            Os.poll(poll, if (waiting == 0) -1 else 1)
            if (poll[2].revents.toInt() != 0) return Os.read(wake, ByteArray(16), 0, 16) > 0
            if (poll[1].revents.toInt() != 0) {
                val count = Os.read(replies, inbound, 0, mtu)
                check(count > 0)
                if (shouldForwardUdp(inbound, count, dns, exiting)) forwarder.resolve(inbound.copyOf(count))
                else writePacket(tun, inbound, count)
            }
            if (waiting == 0 && poll[0].revents.toInt() != 0) {
                waiting = Os.read(tun, outbound, 0, mtu)
                check(waiting > 0)
            }
            if (waiting > 0 && Packet.input(handle, outbound, waiting)) waiting = 0
        }
    } finally {
        forwarder.close()
    }
}
