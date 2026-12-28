package dev.latchet.app

import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import org.json.JSONException
import org.json.JSONObject

/** What the join dialog can say about a key before it is used. */
internal sealed interface Preview {
    data object Looking : Preview
    data class Network(val name: String, val suffix: String) : Preview
    /** A self-hosted server, or the hosted one while it can't be reached. */
    data class Server(val host: String) : Preview
    data object Dead : Preview
}

internal data class JoinForm(
    val key: String,
    /** The key came from the camera, so the dialog only asks for the name. */
    val scanned: Boolean,
    val name: String,
    val preview: Preview? = null,
)

private fun payload(json: String): Pair<String, String>? = try {
    val fields = JSONObject(json)
    val server = fields.opt("u") as? String
    val secret = fields.opt("s") as? String
    if (server == null || secret == null) null else server to secret
} catch (_: JSONException) { null }

internal fun keyHash(key: String): String? = keyTarget(key, ::payload)?.hash

/**
 * Whether [suffix] is the one of a network this device is in. It only warns: a network can have the suffix of
 * another one, and the tunnel refuses a second join of the same network.
 */
internal fun alreadyJoined(saved: List<SavedNetwork>, suffix: String?): Boolean {
    val wanted = suffix?.trim('.')?.takeIf { it.isNotEmpty() } ?: return false
    return saved.any { it.suffix?.trim('.').equals(wanted, ignoreCase = true) }
}

/** A network to join: what the key leads to, and the name this device asks for. */
internal class PendingJoin(val key: String, val name: String? = null, val network: String? = null)

/** Holds a join across rotation in memory only, so the key never reaches saved instance state. */
internal class Join : ViewModel() {
    var form by mutableStateOf<JoinForm?>(null)
        private set
    var pending: PendingJoin? = null
    private var lookup: Job? = null

    fun open(scanned: String? = null) {
        form = JoinForm("", scanned != null, deviceName(Build.MODEL))
        type(scanned.orEmpty())
    }

    fun rename(name: String) {
        form = form?.copy(name = name)
    }

    fun close() {
        lookup?.cancel()
        form = null
    }

    fun type(key: String) {
        lookup?.cancel()
        val target = keyTarget(key, ::payload)
        val hash = target?.hash
        form = form?.copy(key = key, preview = if (hash != null) Preview.Looking else target?.let { Preview.Server(it.server) })
        if (hash == null) return
        lookup = viewModelScope.launch {
            // Not a child of this job: a blocking request ignores cancellation and would outlast the time limit.
            val request = viewModelScope.async(Dispatchers.IO) { runCatching { preview(hash) }.getOrNull() }
            val found = withTimeoutOrNull(10000) { request.await() }
            form = form?.copy(preview = found ?: Preview.Server(target.server))
        }
    }
}
