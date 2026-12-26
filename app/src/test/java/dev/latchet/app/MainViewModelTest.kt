package dev.latchet.app

import android.app.Activity
import android.content.Context
import dev.latchet.LatchetException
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
import java.io.IOException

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

    @Test fun signInFailureStaysOnSignWithTypedErrorAndSupportsRetry() = runBlocking {
        val cases = listOf(
            LoginException(LoginFailure.DENIED) to R.string.login_denied,
            LoginException(LoginFailure.EXPIRED) to R.string.login_expired,
            LoginException(LoginFailure.NETWORK) to R.string.login_network,
            LoginException(LoginFailure.UNKNOWN) to R.string.login_error,
            IOException("offline") to R.string.login_network,
            IllegalStateException("unexpected") to R.string.login_error,
        )
        for ((error, expectedRes) in cases) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            var attempt = 0
            val grant = SignIn.Ready("latchet1.secret", "pixel-9", "Studio")
            val model = MainViewModel(
                testScope = scope,
                mainDispatcher = Dispatchers.Unconfined,
                ioDispatcher = Dispatchers.Unconfined,
                runLogin = { show ->
                    if (++attempt == 1) throw error
                    show("ABCD-1234")
                    grant
                },
            )
            try {
                model.startSignIn()
                assertEquals(Route.Sign, model.route)
                assertNull(model.problem)
                assertEquals(SignIn.Failed(expectedRes), model.signIn)

                // Retrying from SignIn.Failed stays on Route.Sign and can succeed.
                model.startSignIn()
                assertEquals(Route.Sign, model.route)
                assertNull(model.problem)
                assertEquals(grant, model.signIn)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun tokenErrorReasonClassifiesDeviceAuthErrors() {
        assertEquals(LoginFailure.DENIED, tokenErrorReason("access_denied"))
        assertEquals(LoginFailure.EXPIRED, tokenErrorReason("expired_token"))
        assertEquals(LoginFailure.UNKNOWN, tokenErrorReason("invalid_grant"))
        assertEquals(LoginFailure.UNKNOWN, tokenErrorReason(null))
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
            "weird_error" to ProbeOutcome.Message(R.string.dial_failed),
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

    @Test fun peerFilterUpdatesAndSurvivesNavigationToPeerAndBack() {
        val model = MainViewModel()
        assertEquals(PeerFilter(), model.peerFilter)

        model.updatePeerQuery("prod")
        model.toggleOnlineOnly()
        model.togglePeerTag("prod")
        model.togglePeerTag("db")
        assertEquals(
            PeerFilter(query = "prod", onlineOnly = true, selectedTags = setOf("prod", "db")),
            model.peerFilter,
        )

        // Round-trip navigation to Route.Peer preserves search and filter selections.
        model.go(Route.Peer("peer-1"))
        model.go(Route.Home)
        assertEquals(
            PeerFilter(query = "prod", onlineOnly = true, selectedTags = setOf("prod", "db")),
            model.peerFilter,
        )

        // Toggling an active tag removes it; clearPeerFilter resets everything.
        model.togglePeerTag("db")
        assertEquals(setOf("prod"), model.peerFilter.selectedTags)
        model.clearPeerFilter()
        assertEquals(PeerFilter(), model.peerFilter)
    }

    @Test fun forgetNetworkResetsPeerFilterOnSuccessOnly() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val model = MainViewModel(testScope = scope, mainDispatcher = Dispatchers.Unconfined)
        val screens = MutableStateFlow(Screen(phase = Phase.OFFLINE))
        try {
            model.updatePeerQuery("api")
            model.toggleOnlineOnly()
            model.togglePeerTag("prod")
            val active = PeerFilter(query = "api", onlineOnly = true, selectedTags = setOf("prod"))
            assertEquals(active, model.peerFilter)

            // Failed forget keeps current filter state.
            model.forgetNetwork(screens, stop = {}, delete = { false })
            assertEquals(R.string.forget_failed, model.problem)
            assertEquals(active, model.peerFilter)

            // Successful forget resets filter state.
            model.forgetNetwork(screens, stop = {}, delete = { true })
            assertNull(model.problem)
            assertEquals(PeerFilter(), model.peerFilter)
        } finally {
            scope.cancel()
        }
    }
}
