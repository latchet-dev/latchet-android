package dev.latchet.app

import android.net.DnsResolver
import android.os.SystemClock
import android.system.*
import dev.latchet.Latchet
import dev.latchet.Node
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.concurrent.Semaphore

internal object Packet {
    init {
        // The SDK loads the library these functions are in.
        Latchet.version
    }

    /** Opens an interface without any network; it keeps its addresses in [dir]. Zero when it fails. */
    external fun open(dir: String, fd: Int): Long
    external fun add(handle: Long, node: Node): Boolean
    /** A network that is reserved waits in its place for its next node. */
    external fun remove(handle: Long, node: Node)
    /** Keeps the names and routes of the network saved in [dir] for it while its node is not there. */
    external fun reserve(handle: Long, dir: String): Boolean
    /** Frees what a network had. Only for one this device is no longer in. */
    external fun release(handle: Long, dir: String)
    external fun setTarget(handle: Long, tunFd: Int, dns: ByteArray?)
    /** [dir] is where the network of the exit node is saved, or null while none is on. One that is not there holds the traffic. */
    external fun chooseExit(handle: Long, dir: String?, key: String?): Boolean
    external fun describe(handle: Long): String
    /** Whether no network owns the name [question] asks for. */
    external fun mayForward(handle: Long, question: ByteArray): Boolean
    /** False while the queue is full; offer the same packet again. */
    external fun input(handle: Long, bytes: ByteBuffer, length: Int): Boolean
    /** Resets TCP flows for withdrawn CIDR prefixes while the current TUN descriptor is active. */
    external fun resetRoutes(handle: Long, routes: Array<String>): Boolean
    /** Resets all TCP flows while the current TUN descriptor is active. */
    external fun resetAll(handle: Long): Boolean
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

/** Says that the name could not be looked up. Without an answer an app waits for seconds and then gives up. */
internal fun udpFailure(question: ByteArray): ByteArray = question.copyOf().apply {
    this[2] = 0x81.toByte() // response, recursion desired
    this[3] = 0x82.toByte() // recursion available, server failure
}

/** The IP packet in [reply], without its DNS message, around [payload]. */
internal fun udpReply(reply: ByteArray, payload: ByteArray): ByteArray {
    val out = reply.copyOf(28 + payload.size)
    payload.copyInto(out, 28)
    reply.copyInto(out, 28, 28, 30) // the query's own ID
    val ip = ByteBuffer.wrap(out)
    ip.putShort(2, out.size.toShort())
    ip.putShort(24, (out.size - 20).toShort())
    ip.putShort(26, 0) // UDP checksum is optional for IPv4.
    ip.putShort(10, 0)
    var sum = (0 until 20 step 2).sumOf { ip.getShort(it).toInt() and 65535 }
    while (sum > 65535) sum = (sum and 65535) + (sum ushr 16)
    ip.putShort(10, sum.inv().toShort())
    return out
}

/** Asks the system for the names no network has. One serves an interface for as long as its [tun] is open. */
internal class Forwarder(private val tun: FileDescriptor, private val handle: Long) {
    // Pages with many names ask for all of them at once.
    private val slots = Semaphore(256)
    private var closed = false

    @Synchronized fun close() { closed = true }

    fun resolve(reply: ByteArray) {
        val query = reply.copyOfRange(28, reply.size)
        query[2] = 1
        query[3] = 0
        if (!Packet.mayForward(handle, query)) return
        if (!slots.tryAcquire()) return send(udpReply(reply, udpFailure(query)))
        // This app is excluded from the VPN. Android uses the phone's current
        // resolver, including its Private DNS configuration.
        DnsResolver.getInstance().rawQuery(null, query, DnsResolver.FLAG_EMPTY, Runnable::run, null,
            object : DnsResolver.Callback<ByteArray> {
                override fun onError(error: DnsResolver.DnsException) {
                    slots.release()
                    send(udpReply(reply, udpFailure(query)))
                }
                override fun onAnswer(answer: ByteArray, rcode: Int) {
                    slots.release()
                    send(udpReply(reply, if (answer.size < 12) udpFailure(query) else udpAnswer(query, answer)))
                }
            })
    }

    // The system can take the interface away at any time, and then nobody waits for this.
    @Synchronized private fun send(packet: ByteArray) {
        if (!closed) runCatching { writePacket(tun, packet, packet.size) }
    }
}

private fun writePacket(fd: FileDescriptor, data: ByteArray, length: Int) {
    try {
        Os.write(fd, data, 0, length)
    } catch (e: ErrnoException) {
        if (e.errno != OsConstants.EAGAIN) throw e
    }
}

internal const val INITIAL_RETRY_MS = 1
internal const val MAX_RETRY_MS = 64

internal fun nextRetryDelayMs(currentMs: Int): Int =
    if (currentMs <= 0) INITIAL_RETRY_MS else (currentMs * 2).coerceAtMost(MAX_RETRY_MS)

internal fun pumpPollTimeoutMs(waiting: Int, retryDelayMs: Int, leftMs: Long?): Int {
    val boundedLeft = leftMs?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt()
    if (waiting == 0) return boundedLeft ?: -1
    val delay = retryDelayMs.coerceIn(INITIAL_RETRY_MS, MAX_RETRY_MS)
    return if (boundedLeft == null) delay else minOf(delay, boundedLeft)
}

/**
 * Carries packets until [wake] is closed or written to, or for [limitMs] when that is not null.
 * False when it was closed.
 */
internal fun pump(tun: FileDescriptor, replies: FileDescriptor, wake: FileDescriptor,
                  handle: Long, forwarder: Forwarder, mtu: Int, limitMs: Long? = null): Boolean {
    val end = limitMs?.let { SystemClock.elapsedRealtime() + it }
    val poll = arrayOf(tun, replies, wake).map {
        StructPollfd().apply { fd = it; events = OsConstants.POLLIN.toShort() }
    }.toTypedArray()
    val outbound = ByteBuffer.allocateDirect(mtu)
    val inbound = ByteArray(mtu)
    // A packet the library had no room for. The tun is not read again until
    // it is taken, so the system holds the rest instead of losing it.
    var waiting = 0
    var retryDelayMs = 0
    while (true) {
        poll[0].events = if (waiting == 0) OsConstants.POLLIN.toShort() else 0
        val left = end?.let { it - SystemClock.elapsedRealtime() }
        if (left != null && left <= 0) return true
        Os.poll(poll, pumpPollTimeoutMs(waiting, retryDelayMs, left))
        if (poll[2].revents.toInt() != 0) return Os.read(wake, ByteArray(16), 0, 16) > 0
        if (poll[1].revents.toInt() != 0) {
            val count = Os.read(replies, inbound, 0, mtu)
            check(count > 0)
            forwarder.resolve(inbound.copyOf(count))
        }
        if (waiting == 0 && poll[0].revents.toInt() != 0) {
            outbound.clear()
            waiting = Os.read(tun, outbound)
            check(waiting > 0)
        }
        if (waiting > 0) {
            if (Packet.input(handle, outbound, waiting)) {
                waiting = 0
                retryDelayMs = 0
            } else {
                retryDelayMs = nextRetryDelayMs(retryDelayMs)
            }
        }
    }
}
