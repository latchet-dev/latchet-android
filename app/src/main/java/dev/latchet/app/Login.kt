package dev.latchet.app

import android.os.Build
import android.os.SystemClock
import dev.latchet.Latchet
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ReceiveChannel
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal const val HOST = "https://app.latchet.dev"
internal const val RESUME_WAKE_DEBOUNCE_MS = 1_000L

internal enum class LoginFailure {
    DENIED,
    EXPIRED,
    NETWORK,
    UNKNOWN,
}

internal class LoginException(
    val reason: LoginFailure,
    cause: Throwable? = null,
) : Exception(reason.name, cause)

internal fun tokenErrorReason(code: String?): LoginFailure = when (code) {
    "access_denied" -> LoginFailure.DENIED
    "expired_token" -> LoginFailure.EXPIRED
    else -> LoginFailure.UNKNOWN
}

internal fun expiryMinutes(expiresInSeconds: Long): Int =
    ((expiresInSeconds.coerceAtLeast(1L) + 30L) / 60L).toInt().coerceAtLeast(1)

internal data class TokenPollResponse<T>(
    val status: Int,
    val grant: T? = null,
    val errorCode: String? = null,
)

internal suspend fun awaitPollDelay(
    delayMs: Long,
    wake: ReceiveChannel<Unit>?,
    minDelayMs: Long = RESUME_WAKE_DEBOUNCE_MS,
    nowMs: () -> Long = SystemClock::elapsedRealtime,
    sleep: suspend (Long) -> Unit = { delay(it) },
) {
    if (delayMs <= 0L) return
    if (wake == null) {
        sleep(delayMs)
        return
    }
    val startedAt = nowMs()
    val done = CompletableDeferred<Unit>()
    coroutineScope {
        val timer = launch {
            sleep(delayMs)
            done.complete(Unit)
        }
        val listener = launch {
            wake.receiveCatching().getOrNull() ?: return@launch
            val remainingMin = minDelayMs.coerceAtMost(delayMs) - (nowMs() - startedAt).coerceAtLeast(0L)
            if (remainingMin > 0L) sleep(remainingMin)
            done.complete(Unit)
        }
        try {
            done.await()
        } finally {
            timer.cancel()
            listener.cancel()
        }
    }
}

internal suspend fun <T> pollDeviceToken(
    initialWaitSeconds: Long,
    wake: ReceiveChannel<Unit>? = null,
    awaitDelay: suspend (Long, ReceiveChannel<Unit>?) -> Unit = { ms, ch -> awaitPollDelay(ms, ch) },
    request: suspend () -> TokenPollResponse<T>,
): T {
    var wait = initialWaitSeconds.coerceIn(1, 60)
    var grant: T? = null
    var failures = 0
    while (grant == null) {
        awaitDelay(wait * 1000, wake)
        // A phone loses its connection briefly while the browser is in front; keep polling like the CLI does.
        val response = try {
            request().also { failures = 0 }
        } catch (e: IOException) {
            if (++failures >= 5) throw LoginException(LoginFailure.NETWORK, e)
            continue
        }
        when (response.status) {
            200 -> grant = response.grant ?: throw LoginException(LoginFailure.UNKNOWN)
            429, in 500..599 -> wait = (wait + 5).coerceAtMost(60)
            400 -> when (response.errorCode) {
                "authorization_pending" -> Unit
                "slow_down" -> wait = (wait + 5).coerceAtMost(60)
                else -> throw LoginException(tokenErrorReason(response.errorCode))
            }
            else -> throw LoginException(LoginFailure.UNKNOWN)
        }
    }
    return grant
}

private fun post(path: String, body: JSONObject, timeout: Int = 20000): Pair<Int, JSONObject> {
    val request = URL("$HOST/api/v1/$path").openConnection() as HttpsURLConnection
    try {
        request.instanceFollowRedirects = false
        request.connectTimeout = timeout
        request.readTimeout = timeout
        request.requestMethod = "POST"
        request.setRequestProperty("Content-Type", "application/json")
        request.doOutput = true
        request.outputStream.use { it.write(body.toString().toByteArray()) }
        val status = request.responseCode
        if (status == 429 || status >= 500) return status to JSONObject()
        val stream = if (status == 200) request.inputStream else request.errorStream
        val bytes = ByteArray(65537)
        var size = 0
        stream.use {
            while (true) {
                val count = it.read(bytes, size, bytes.size - size)
                if (count < 0) break
                size += count
                require(size < bytes.size)
            }
        }
        return status to JSONObject(String(bytes, 0, size, Charsets.UTF_8))
    } finally {
        request.disconnect()
    }
}

internal suspend fun login(
    show: (String, Long) -> Unit,
    wake: ReceiveChannel<Unit>? = null,
): JSONObject = withTimeoutOrNull(600000L) {
    val (status, auth) = try {
        post("device/authorize", JSONObject().put("hostname", deviceName(Build.MODEL))
            .put("os", "android").put("arch", Build.SUPPORTED_ABIS.first()).put("version", Latchet.version))
    } catch (e: IOException) {
        throw LoginException(LoginFailure.NETWORK, e)
    }
    if (status == 429 || status >= 500) throw LoginException(LoginFailure.NETWORK)
    if (status != 200) throw LoginException(LoginFailure.UNKNOWN)
    val code = auth.getString("user_code")
    require(code.matches(Regex("[0-9A-Z]{4}-[0-9A-Z]{4}")))
    val expiresInSeconds = auth.optLong("expires_in", 600).coerceIn(1, 600)
    show(code, expiresInSeconds)
    val body = JSONObject().put("device_code", auth.getString("device_code"))
    val initialWait = auth.optLong("interval", 5).coerceIn(1, 60)
    withTimeoutOrNull(expiresInSeconds * 1000) {
        pollDeviceToken(initialWaitSeconds = initialWait, wake = wake) {
            val (http, response) = post("device/token", body)
            TokenPollResponse(
                status = http,
                grant = if (http == 200) response else null,
                errorCode = if (http == 400) response.optJSONObject("error")?.optString("code") else null,
            )
        }
    } ?: throw LoginException(LoginFailure.EXPIRED)
} ?: throw LoginException(LoginFailure.EXPIRED)

/** Null when the service cannot tell; the key may still work. */
internal fun preview(hash: String): Preview? {
    val (status, reply) = post("join-keys/preview", JSONObject().put("key_hash", hash), 10000)
    // A 404 without our error body comes from something in between, not from the key.
    if (status == 404) return Preview.Dead.takeIf { reply.optJSONObject("error")?.opt("code") == "not_found" }
    val name = reply.opt("network") as? String ?: return null
    val suffix = reply.opt("suffix") as? String ?: return null
    if (status != 200 || name.isEmpty() || name.length > 128 || suffix.length > 253 ||
        (name + suffix).any(Char::isISOControl)) return null
    return Preview.Network(name, suffix)
}
