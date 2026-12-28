package dev.latchet.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class LoginTest {

    @Test fun expiryMinutesRoundsToWholeMinutesWithOneMinuteFloor() {
        assertEquals(1, expiryMinutes(0L))
        assertEquals(1, expiryMinutes(1L))
        assertEquals(1, expiryMinutes(29L))
        assertEquals(1, expiryMinutes(45L))
        assertEquals(1, expiryMinutes(60L))
        assertEquals(1, expiryMinutes(89L))
        assertEquals(2, expiryMinutes(90L))
        assertEquals(5, expiryMinutes(300L))
        assertEquals(9, expiryMinutes(540L))
        assertEquals(10, expiryMinutes(599L))
        assertEquals(10, expiryMinutes(600L))
    }

    @Test fun awaitPollDelaySleepsFullDurationWithoutWake() = runBlocking {
        val wake = Channel<Unit>(Channel.CONFLATED)
        val sleeps = mutableListOf<Long>()
        awaitPollDelay(
            delayMs = 5_000L,
            wake = wake,
            nowMs = { 1_000L },
            sleep = { ms -> sleeps += ms },
        )
        assertEquals(listOf(5_000L), sleeps)
    }

    @Test fun awaitPollDelayWakesImmediatelyAfterMinDebounceWindow() = runBlocking {
        val wake = Channel<Unit>(Channel.CONFLATED)
        var clock = 10_000L
        val timerStarted = CompletableDeferred<Unit>()
        val timerCancelled = CompletableDeferred<Unit>()
        val sleeps = mutableListOf<Long>()

        val job = launch {
            awaitPollDelay(
                delayMs = 5_000L,
                wake = wake,
                minDelayMs = 1_000L,
                nowMs = { clock },
                sleep = { ms ->
                    sleeps += ms
                    timerStarted.complete(Unit)
                    try {
                        CompletableDeferred<Unit>().await()
                    } catch (e: CancellationException) {
                        timerCancelled.complete(Unit)
                        throw e
                    }
                },
            )
        }

        withTimeout(2_000) { timerStarted.await() }
        clock += 2_500L
        wake.trySend(Unit)
        withTimeout(2_000) {
            job.join()
            timerCancelled.await()
        }
        assertEquals(listOf(5_000L), sleeps)
    }

    @Test fun awaitPollDelayEnforcesRemainingDebounceWhenWakeArrivesTooEarly() = runBlocking {
        val wake = Channel<Unit>(Channel.CONFLATED)
        var clock = 10_000L
        val timerStarted = CompletableDeferred<Unit>()
        val debounceSleep = CompletableDeferred<Long>()

        val job = launch {
            awaitPollDelay(
                delayMs = 5_000L,
                wake = wake,
                minDelayMs = 1_000L,
                nowMs = { clock },
                sleep = { ms ->
                    if (ms == 5_000L) {
                        timerStarted.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    } else {
                        debounceSleep.complete(ms)
                    }
                },
            )
        }

        withTimeout(2_000) { timerStarted.await() }
        clock += 300L
        wake.trySend(Unit)
        assertEquals(700L, withTimeout(2_000) { debounceSleep.await() })
        withTimeout(2_000) { job.join() }
    }

    @Test fun pollDeviceTokenPreservesBackoffRulesAcrossSlowDown429And5xx() = runBlocking {
        val delays = mutableListOf<Long>()
        val responses = ArrayDeque(
            listOf(
                TokenPollResponse<String>(status = 400, errorCode = "authorization_pending"),
                TokenPollResponse<String>(status = 400, errorCode = "slow_down"),
                TokenPollResponse<String>(status = 429),
                TokenPollResponse<String>(status = 503),
                TokenPollResponse<String>(status = 400, errorCode = "authorization_pending"),
                TokenPollResponse<String>(status = 200, grant = "ok"),
            )
        )
        val grant = pollDeviceToken(
            initialWaitSeconds = 5L,
            wake = Channel(Channel.CONFLATED),
            awaitDelay = { ms, _ -> delays += ms },
            request = { responses.removeFirst() },
        )
        assertEquals("ok", grant)
        assertEquals(listOf(5_000L, 5_000L, 10_000L, 15_000L, 20_000L, 20_000L), delays)
    }

    @Test fun pollDeviceTokenThrowsTypedFailureOnDeniedExpiredAndRepeatedNetworkErrors() = runBlocking {
        try {
            pollDeviceToken<String>(
                initialWaitSeconds = 5L,
                awaitDelay = { _, _ -> },
                request = { TokenPollResponse(status = 400, errorCode = "access_denied") },
            )
            fail("Expected LoginException(DENIED)")
        } catch (e: LoginException) {
            assertEquals(LoginFailure.DENIED, e.reason)
        }

        try {
            pollDeviceToken<String>(
                initialWaitSeconds = 5L,
                awaitDelay = { _, _ -> },
                request = { TokenPollResponse(status = 400, errorCode = "expired_token") },
            )
            fail("Expected LoginException(EXPIRED)")
        } catch (e: LoginException) {
            assertEquals(LoginFailure.EXPIRED, e.reason)
        }

        var attempts = 0
        try {
            pollDeviceToken<String>(
                initialWaitSeconds = 5L,
                awaitDelay = { _, _ -> },
                request = {
                    attempts++
                    throw IOException("offline")
                },
            )
            fail("Expected LoginException(NETWORK)")
        } catch (e: LoginException) {
            assertEquals(LoginFailure.NETWORK, e.reason)
            assertEquals(5, attempts)
        }
    }
}
