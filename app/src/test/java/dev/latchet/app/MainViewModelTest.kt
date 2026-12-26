package dev.latchet.app

import android.app.Activity
import android.content.Context
import dev.latchet.LatchetException
import dev.latchet.Peer
import dev.latchet.PeerStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class MainViewModelTest {

    @Test fun hasNoArgConstructorAndHoldsNoAndroidContextOrActivityFields() {
        val model = MainViewModel()
        assertEquals(Route.Home, model.route)
        assertNull(model.problem)
        assertEquals(SignIn.Preparing, model.signIn)

        for (field in MainViewModel::class.java.declaredFields) {
            assertFalse(
                "MainViewModel must not hold a Context field: ${field.name}",
                Context::class.java.isAssignableFrom(field.type),
            )
            assertFalse(
                "MainViewModel must not hold an Activity field: ${field.name}",
                Activity::class.java.isAssignableFrom(field.type),
            )
        }
    }

    @Test fun signInTransitionsFromPreparingToCodeToReady() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val approve = CompletableDeferred<SignIn.Ready>()
        val codeShown = CompletableDeferred<Unit>()
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Default,
            runLogin = { show ->
                show("ABCD-1234")
                codeShown.complete(Unit)
                approve.await()
            },
        )
        try {
            model.problem = R.string.failure
            model.startSignIn()

            assertEquals(Route.Sign, model.route)
            assertNull(model.problem)
            withTimeout(2000) { codeShown.await() }
            assertEquals(SignIn.Code("ABCD-1234"), model.signIn)

            val grant = SignIn.Ready("latchet1.secret", "pixel-9", "Studio")
            approve.complete(grant)
            withTimeout(2000) {
                while (model.signIn != grant) kotlinx.coroutines.delay(5)
            }
            assertEquals(Route.Sign, model.route)
            assertEquals(grant, model.signIn)
            assertNull(model.problem)
        } finally {
            scope.cancel()
        }
    }

    @Test fun signInFailureRoutesToHomeWithLoginError() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            runLogin = { throw IllegalStateException("network down") },
        )
        try {
            model.startSignIn()
            assertEquals(Route.Home, model.route)
            assertEquals(R.string.login_error, model.problem)
            assertEquals(SignIn.Preparing, model.signIn)
        } finally {
            scope.cancel()
        }
    }

    @Test fun navigatingAwayFromSignCancelsLoginJobAndResetsState() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Default,
            runLogin = { show ->
                show("WXYZ-9876")
                started.complete(Unit)
                try {
                    CompletableDeferred<SignIn.Ready>().await()
                } catch (e: CancellationException) {
                    cancelled.complete(Unit)
                    throw e
                }
            },
        )
        try {
            model.startSignIn()
            withTimeout(2000) { started.await() }
            assertEquals(SignIn.Code("WXYZ-9876"), model.signIn)

            model.go(Route.Home)
            withTimeout(2000) { cancelled.await() }
            assertEquals(Route.Home, model.route)
            assertEquals(SignIn.Preparing, model.signIn)
            assertNull(model.problem)
        } finally {
            scope.cancel()
        }
    }

    @Test fun routeAndProblemSurviveAcrossNonSignRoutes() {
        val model = MainViewModel()
        model.problem = R.string.denied
        model.go(Route.Diagnose)
        assertEquals(Route.Diagnose, model.route)
        assertEquals(R.string.denied, model.problem)

        model.go(Route.Scan)
        assertEquals(Route.Scan, model.route)
        assertEquals(R.string.denied, model.problem)

        model.go(Route.Home)
        assertEquals(Route.Home, model.route)
        assertEquals(R.string.denied, model.problem)
    }

    @Test fun leavingSignClearsItsError() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            runLogin = { SignIn.Ready("latchet1.secret", "pixel-9", "Studio") },
        )
        try {
            model.startSignIn()
            model.problem = R.string.denied
            model.go(Route.Home)
            assertNull(model.problem)
        } finally {
            scope.cancel()
        }
    }

    @Test fun peerProbeValidatesPortAndNodeAndCompletesWithElapsedTime() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var clock = 1000L
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            nowMs = { clock },
        )
        try {
            model.go(Route.Peer("peer-1"))
            model.updatePort("peer-1", "a2b2c")
            assertEquals("22", model.peerProbe.port)

            // Non-active peer key update is ignored.
            model.updatePort("peer-other", "8080")
            assertEquals("22", model.peerProbe.port)

            // Invalid port fails without starting probe.
            model.updatePort("peer-1", "70000")
            assertFalse(model.startProbeWith("peer-1") { _, _ -> })
            assertEquals(ProbeOutcome.Message(R.string.port_invalid), model.peerProbe.outcome)
            assertFalse(model.peerProbe.testing)

            // Null dial (VPN off) fails with dial_off.
            model.updatePort("peer-1", "22")
            assertFalse(model.startProbeWith("peer-1", null))
            assertEquals(ProbeOutcome.Message(R.string.dial_off), model.peerProbe.outcome)
            assertFalse(model.peerProbe.testing)

            // Valid probe succeeds and records elapsed time.
            assertTrue(model.startProbeWith("peer-1") { _, _ -> clock += 42L })
            assertFalse(model.peerProbe.testing)
            assertEquals(ProbeOutcome.Reachable(22, 42L), model.peerProbe.outcome)
        } finally {
            scope.cancel()
        }
    }

    @Test fun leavingPeerOrSwitchingPeerCancelsInFlightProbeAndResetsState() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val probeStarted = CompletableDeferred<Unit>()
        val probeCancelled = CompletableDeferred<Unit>()
        val model = MainViewModel(
            testScope = scope,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Default,
            nowMs = { 0L },
        )
        try {
            model.go(Route.Peer("peer-a"))
            model.updatePort("peer-a", "443")
            assertTrue(model.startProbeWith("peer-a") { _, _ ->
                probeStarted.complete(Unit)
                try {
                    CompletableDeferred<Unit>().await()
                } catch (e: CancellationException) {
                    probeCancelled.complete(Unit)
                    throw e
                }
            })
            withTimeout(2000) { probeStarted.await() }
            assertTrue(model.peerProbe.testing)

            // Navigating to the same peer preserves in-flight probe state.
            model.go(Route.Peer("peer-a"))
            assertTrue(model.peerProbe.testing)
            assertEquals("443", model.peerProbe.port)

            // Navigating to a different peer cancels the probe and resets state.
            model.go(Route.Peer("peer-b"))
            withTimeout(2000) { probeCancelled.await() }
            assertEquals(PeerProbeState(key = "peer-b"), model.peerProbe)

            // Leaving Route.Peer clears peerProbe completely.
            model.updatePort("peer-b", "80")
            model.go(Route.Home)
            assertEquals(PeerProbeState(), model.peerProbe)
        } finally {
            scope.cancel()
        }
    }

    @Test fun forgetKeepsRunningInTheModelUntilTheTunnelIsIdle() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = MainViewModel(testScope = scope, mainDispatcher = Dispatchers.Unconfined)
        val screens = MutableStateFlow(Screen(phase = Phase.CONNECTED))
        var stopped = 0
        var deleted = 0
        try {
            val stop = { stopped++; screens.value = screens.value.copy(phase = Phase.STOPPING) }
            model.forgetNetwork(screens, stop) { deleted++; false }
            model.forgetNetwork(screens, stop) { deleted++; false }
            assertTrue(model.forgetting)
            assertEquals(1, stopped)
            assertEquals(0, deleted)
            screens.value = Screen()
            assertEquals(1, deleted)
            assertFalse(model.forgetting)
            assertEquals(R.string.forget_failed, model.problem)
        } finally {
            scope.cancel()
        }
    }

    @Test fun probePortMapsLatchetAndGenericErrorsToResourceBackedOutcomes() = runBlocking {
        val cases = listOf(
            "port_not_published" to ProbeOutcome.Message(R.string.dial_not_published),
            "service_unavailable" to ProbeOutcome.Message(R.string.dial_unavailable),
            "policy_denied" to ProbeOutcome.Message(R.string.dial_denied),
            "peer_paused" to ProbeOutcome.Message(R.string.dial_paused),
            "peer_unreachable" to ProbeOutcome.Message(R.string.dial_unreachable),
            "timeout" to ProbeOutcome.Message(R.string.dial_unreachable),
            "not_running" to ProbeOutcome.Message(R.string.dial_off),
            "weird_error" to ProbeOutcome.Failed("weird_error"),
        )
        for ((code, expected) in cases) {
            val actual = probePort(
                dial = { _, _ -> throw LatchetException(1, code, "failed", "") },
                key = "peer-1",
                port = 22,
                nowMs = { 0L },
            )
            assertEquals(code, expected, actual)
            assertFalse(actual.good)
        }

        val generic = probePort(
            dial = { _, _ -> throw IllegalStateException("closed") },
            key = "peer-1",
            port = 22,
            nowMs = { 0L },
        )
        assertEquals(ProbeOutcome.Message(R.string.dial_off), generic)
        assertFalse(generic.good)
    }

    @Test fun lastPeerSnapshotPersistsForActivePeerAndClearsOnNavigation() {
        val model = MainViewModel()
        val initial = PeerStatus(
            Peer(name = "studio-mac", key = "peer-1", ip6 = "fd7a:115c:a1e0::4", tags = listOf("work", "build")),
            online = true,
            path = "direct",
            rttMs = 14,
        )
        val updated = initial.copy(online = false, path = null, rttMs = null)
        val other = PeerStatus(
            Peer(name = "nas", key = "peer-2", ip6 = "fd7a:115c:a1e0::5", tags = emptyList()),
            online = true,
            path = "relay",
            rttMs = 45,
        )

        model.openPeer(initial)
        assertEquals(Route.Peer("peer-1"), model.route)
        assertEquals(initial, model.lastPeer)

        // Updating the active peer refreshes the snapshot; unrelated peers are ignored.
        model.rememberPeer(updated)
        assertEquals(updated, model.lastPeer)
        model.rememberPeer(other)
        assertEquals(updated, model.lastPeer)

        // Navigating to the same peer preserves the snapshot.
        model.go(Route.Peer("peer-1"))
        assertEquals(updated, model.lastPeer)

        // Switching to a different peer or leaving PeerPage clears the snapshot.
        model.go(Route.Peer("peer-2"))
        assertNull(model.lastPeer)

        model.rememberPeer(other)
        assertEquals(other, model.lastPeer)
        model.go(Route.Home)
        assertNull(model.lastPeer)
    }
}
