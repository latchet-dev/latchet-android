package dev.latchet.app

import java.security.MessageDigest
import java.util.Base64

internal fun deviceName(model: String) = model.lowercase()
    .replace(Regex("[^a-z0-9]+"), "-").trim('-').take(63).trimEnd('-')
    .ifEmpty { "android" }

/** Where a join key leads. [hash] is set only for keys of the hosted service, which can be looked up. */
internal data class KeyTarget(val server: String, val hash: String? = null)

/** Null while [text] is not a whole key. [read] returns the server and secret fields of the key's JSON. */
internal fun keyTarget(text: String, read: (String) -> Pair<String, String>?): KeyTarget? {
    val key = text.trim()
    if (key.toByteArray().size > 3584) return null
    if (key.startsWith("latchet1_")) {
        val parts = key.removePrefix("latchet1_").split('.', limit = 3)
        if (parts.size != 3 || parts[0].length != 26 || parts[1].length != 26 || '.' !in parts[2]) return null
        return KeyTarget(parts[2])
    }
    if (!key.startsWith("latchet1.")) return null
    val json = try {
        String(Base64.getUrlDecoder().decode(key.removePrefix("latchet1.")))
    } catch (_: IllegalArgumentException) { return null }
    val (server, secret) = read(json) ?: return null
    // Only a hash leaves the device, and only to the service that issued the key.
    if (server != "control.latchet.dev:7300") return KeyTarget(server)
    val hash = MessageDigest.getInstance("SHA-256").digest("latchet1.$secret".toByteArray())
    return KeyTarget("latchet.dev", hash.joinToString("") { "%02x".format(it) })
}

internal enum class Phase { OFFLINE, CONNECTING, CONNECTED, STOPPING, ERROR }

internal fun phase(state: String) = when (state) {
    "registered" -> Phase.CONNECTED
    "connecting", "reconnecting", "paused" -> Phase.CONNECTING
    else -> Phase.ERROR
}

internal data class Screen(
    val phase: Phase = Phase.OFFLINE,
    val name: String = "",
    val network: String = "",
    val suffix: String = "",
    val ip6: String = "",
    val peers: List<dev.latchet.PeerStatus> = emptyList(),
    /** The error code behind the last failure or the current reconnect attempt. */
    val code: String? = null,
) {
    val active get() = phase == Phase.CONNECTED || phase == Phase.CONNECTING
}

/** The network's name in the panel, otherwise the suffix its addresses use. */
internal fun networkLabel(screen: Screen, savedName: String?, savedSuffix: String?) =
    listOf(screen.network, savedName, screen.suffix, savedSuffix).firstOrNull { !it.isNullOrBlank() }.orEmpty()

internal fun privateRoute(ip: ByteArray, prefix: Int): Boolean {
    val a = ip[0].toInt() and 255
    val b = ip[1].toInt() and 255
    return when (a) {
        10 -> prefix >= 8
        172 -> b in 16..31 && prefix >= 12
        192 -> b == 168 && prefix >= 16
        100 -> b in 64..127 && prefix >= 10
        else -> false
    }
}
