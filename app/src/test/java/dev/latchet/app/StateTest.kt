package dev.latchet.app

import dev.latchet.Peer
import dev.latchet.PeerStatus
import dev.latchet.PowerMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

class StateTest {
    @Test fun modelBecomesADnsLabel() {
        assertEquals("pixel-9-pro", deviceName(" Pixel 9 (Pro) "))
        assertEquals("android", deviceName("手机"))
        assertEquals("a".repeat(62), deviceName("a".repeat(62) + " Pro"))
    }

    @Test fun reconnectKeepsTheSwitchOnUntilTheNodeStops() {
        assertFalse(Screen().active)
        assertEquals(Phase.CONNECTED, phase("registered"))
        val retry = Screen(phase("reconnecting"))
        assertEquals(Phase.CONNECTING, retry.phase)
        assertTrue(retry.active)
        assertFalse(Screen(phase("failed")).active)
        assertFalse(Screen(phase("stopped")).active)
    }

    @Test fun aNetworkWithoutAPanelNameIsCalledByItsSuffix() {
        assertEquals("Studio", networkLabel(Screen(network = "Studio", suffix = "studio-2"), null, null))
        assertEquals("Studio", networkLabel(Screen(suffix = "studio-2"), "Studio", "studio-2"))
        assertEquals("studio-2", networkLabel(Screen(suffix = "studio-2"), null, null))
        assertEquals("studio-2", networkLabel(Screen(), null, "studio-2"))
        assertEquals("", networkLabel(Screen(), null, null))
    }

    @Test fun onlyHostedKeysAreLookedUpAndOnlyByHash() {
        val secret = "Yk3pQ7rT1mZ9xW2vB4nC6dE8fG0hJ5kL7mN1oP3qR5s"
        fun key(server: String) = "latchet1." + Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"u":"$server","k":"${"9f".repeat(32)}","s":"$secret"}""".toByteArray())
        // org.json is only a stub on the JVM.
        fun read(json: String) = Regex("""^\{"u":"([^"]*)".*"s":"([^"]*)"\}$""").find(json)?.destructured
            ?.let { (u, s) -> u to s }
        fun parse(text: String) = keyTarget(text, ::read)
        assertEquals(KeyTarget("latchet.dev", "0ff2347dde6e2845cc6af8746ae87fc6a69fcd1607224d5e7a1dec9b190574ae"),
            parse(" " + key("control.latchet.dev:7300") + "\n"))
        assertEquals(KeyTarget("control.example.net:7300"), parse(key("control.example.net:7300")))
        assertEquals(KeyTarget("join.example.com"),
            parse("latchet1_aebagbafaydqqcikbmga2dqpca.lropxugvofkmpwcqqufmu5pmde.join.example.com"))
        assertNull(parse("latchet1."))
        assertNull(parse("latchet1.!!"))
        assertNull(parse(key("control.latchet.dev:7300").dropLast(9)))
    }

    @Test fun oversizedDnsReplyInvitesTcpRetryWithOriginalQuestion() {
        val query = byteArrayOf(12, 34, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 2, 0, 1)
        val reply = udpAnswer(query, ByteArray(1600))
        assertArrayEquals(query.copyOfRange(0, 2), reply.copyOfRange(0, 2))
        assertEquals(0x82, reply[2].toInt() and 0x82)
        assertArrayEquals(query.copyOfRange(4, query.size), reply.copyOfRange(4, reply.size))
    }

    @Test fun privateTargetsCannotWidenToAnInternetRoute() {
        fun allows(a: Int, b: Int, bits: Int) = privateRoute(byteArrayOf(a.toByte(), b.toByte(), 0, 0), bits)
        assertTrue(allows(172, 16, 12))
        assertTrue(allows(192, 168, 24))
        assertFalse(allows(172, 16, 11))
        assertFalse(allows(0, 0, 0))
        assertFalse(allows(8, 8, 32))
    }

    @Test fun fullTunnelCoversTheInternetAndLeavesTheLocalNetworkAlone() {
        fun number(ip: String) = ip.split('.').fold(0L) { sum, part -> sum * 256 + part.toLong() }
        fun covered(ip: String) = internetRoutes.count { (net, bits) -> number(ip) shr (32 - bits) == number(net) shr (32 - bits) }
        for (ip in listOf("1.1.1.1", "8.8.8.8", "9.255.255.255", "11.0.0.0", "100.63.255.255", "100.128.0.0",
            "172.15.255.255", "172.32.0.0", "192.167.255.255", "192.169.0.0", "198.19.0.1", "223.255.255.255")) assertEquals(ip, 1, covered(ip))
        for (ip in listOf("0.0.0.0", "10.1.2.3", "100.64.0.1", "127.0.0.1", "169.254.1.1", "172.16.0.1", "172.31.255.255",
            "192.168.1.1", "224.0.0.251", "255.255.255.255")) assertEquals(ip, 0, covered(ip))
    }

    @Test fun exitSwitchSaysWhereTrafficGoes() {
        fun peer(name: String, online: Boolean) = PeerStatus(Peer(name = name, key = name, ip6 = "", tags = emptyList()), online, null, null)
        val screen = Screen(Phase.CONNECTED, exits = listOf("gw1", "gw2"), exiting = true)
        val up = screen.copy(peers = listOf(peer("gw1", false), peer("gw2", true)))
        assertEquals(ExitState.Through("gw2"), exitState(up, true))
        assertEquals(ExitState.Offered("gw2"), exitState(up.copy(exiting = false), false))
        assertEquals(ExitState.Waiting, exitState(up.copy(exiting = false), true))
        assertEquals(ExitState.Unreachable("gw1"), exitState(screen, true))
        assertEquals(ExitState.Missing, exitState(Screen(Phase.CONNECTED), true))
        assertEquals(ExitState.Missing, exitState(Screen(Phase.CONNECTED, exiting = true), true))
        assertEquals(ExitState.Waiting, exitState(Screen(), true))
        assertNull(exitState(Screen(Phase.CONNECTED), false))
    }

    @Test fun notificationWarnsOnlyWhenExitBlocksInternetTraffic() {
        fun peer(name: String, online: Boolean) = PeerStatus(Peer(name = name, key = name, ip6 = "", tags = emptyList()), online, null, null)
        val through = Screen(Phase.CONNECTED, exits = listOf("gw1"), exiting = true, peers = listOf(peer("gw1", true)))
        val unreachable = through.copy(peers = listOf(peer("gw1", false)))
        val missing = Screen(Phase.CONNECTED, exits = emptyList(), exiting = true)

        assertEquals(R.string.notify, notificationText(Screen(Phase.CONNECTED), wanted = false))
        assertEquals(R.string.notify, notificationText(through, wanted = true))
        assertEquals(R.string.notify, notificationText(Screen(Phase.CONNECTING, exits = emptyList(), exiting = true), wanted = true))
        assertEquals(R.string.notify_exit_blocked, notificationText(missing, wanted = true))
        assertEquals(R.string.notify_exit_blocked, notificationText(unreachable, wanted = true))
        // Exit recovery returns to the normal notification.
        assertEquals(R.string.notify, notificationText(through, wanted = true))
        // Turning the exit switch off returns to the normal notification even while no exit exists.
        assertEquals(R.string.notify, notificationText(missing.copy(exiting = false), wanted = false))
        assertEquals(R.string.notify, notificationText(unreachable.copy(exiting = false), wanted = false))
    }

    @Test fun powerModeIsForegroundOnlyWhenUiIsVisibleAndScreenIsOn() {
        assertEquals(PowerMode.FOREGROUND, powerMode(uiVisible = true, screenInteractive = true))
        assertEquals(PowerMode.BACKGROUND, powerMode(uiVisible = false, screenInteractive = true))
        assertEquals(PowerMode.BACKGROUND, powerMode(uiVisible = true, screenInteractive = false))
        assertEquals(PowerMode.BACKGROUND, powerMode(uiVisible = false, screenInteractive = false))
        for (ui in listOf(true, false)) {
            for (screen in listOf(true, false)) {
                assertNotEquals(PowerMode.SILENT, powerMode(ui, screen))
            }
        }
    }

    @Test fun pollingBacksOffOnlyWhenScreenIsOff() {
        assertEquals(SCREEN_ON_POLL_MS, pollIntervalMs(screenInteractive = true))
        assertEquals(SCREEN_OFF_POLL_MS, pollIntervalMs(screenInteractive = false))
    }

    @Test fun briefBackgroundDipDoesNotSwitchOutOfForeground() = runBlocking {
        val raw = MutableStateFlow(PowerMode.FOREGROUND)
        val emitted = mutableListOf<PowerMode>()
        val collector = launch {
            raw.delayBackground(delayMs = 150L).collect { emitted += it }
        }
        delay(30)
        raw.value = PowerMode.BACKGROUND
        delay(40)
        raw.value = PowerMode.FOREGROUND
        delay(200)
        collector.cancel()
        assertEquals(listOf(PowerMode.FOREGROUND), emitted)
    }

    @Test fun sustainedBackgroundSwitchesAfterDelayAndReturnsImmediately() = runBlocking {
        val raw = MutableStateFlow(PowerMode.FOREGROUND)
        val emitted = mutableListOf<PowerMode>()
        val collector = launch {
            raw.delayBackground(delayMs = 100L).collect { emitted += it }
        }
        delay(30)
        assertEquals(listOf(PowerMode.FOREGROUND), emitted)
        raw.value = PowerMode.BACKGROUND
        delay(40)
        assertEquals(listOf(PowerMode.FOREGROUND), emitted)
        delay(120)
        assertEquals(listOf(PowerMode.FOREGROUND, PowerMode.BACKGROUND), emitted)
        raw.value = PowerMode.FOREGROUND
        delay(30)
        assertEquals(listOf(PowerMode.FOREGROUND, PowerMode.BACKGROUND, PowerMode.FOREGROUND), emitted)
        collector.cancel()
    }

    @Test fun reconnectCauseMatchesDiagnoseMapping() {
        assertNull(reconnectCause(null))
        assertEquals(R.string.server_unreachable, reconnectCause("timeout"))
        assertEquals(R.string.server_unreachable, reconnectCause("connection_refused"))
        assertEquals(R.string.removed, reconnectCause("node_removed"))
        assertEquals(R.string.expired, reconnectCause("node_expired"))
        assertEquals(R.string.key_dead, reconnectCause("join_secret_expired"))
        assertEquals(R.string.key_unreadable, reconnectCause("invalid_join_token"))
        assertEquals(R.string.full, reconnectCause("node_limit"))
        assertEquals(R.string.outdated, reconnectCause("version_unsupported"))
    }

    @Test fun inlineForgetAppearsOnlyForRemovedOrExpiredErrors() {
        assertTrue(requiresForget(Screen(phase = Phase.ERROR, code = "node_removed")))
        assertTrue(requiresForget(Screen(phase = Phase.ERROR, code = "node_expired")))
        assertFalse(requiresForget(Screen(phase = Phase.ERROR, code = "node_limit")))
        assertFalse(requiresForget(Screen(phase = Phase.ERROR, code = null)))
        assertFalse(requiresForget(Screen(phase = Phase.CONNECTING, code = "node_removed")))
        assertFalse(requiresForget(Screen(phase = Phase.OFFLINE, code = "node_expired")))
    }

    @Test fun disconnectAndForgetDeletesImmediatelyWhenAlreadyIdle() = runBlocking {
        for (phase in listOf(Phase.OFFLINE, Phase.ERROR)) {
            val screens = MutableStateFlow(Screen(phase = phase))
            var stopped = 0
            var deleted = 0
            assertTrue(disconnectAndForget(screens, stop = { stopped++ }, delete = { deleted++; true }))
            assertEquals(0, stopped)
            assertEquals(1, deleted)
        }
    }

    @Test fun disconnectAndForgetWaitsForIdleBeforeDeletingWhenActive() = runBlocking {
        val screens = MutableStateFlow(Screen(phase = Phase.CONNECTED, name = "pixel-9"))
        var stopped = 0
        var deleted = 0
        val job = launch {
            assertTrue(disconnectAndForget(screens, stop = {
                stopped++
                screens.value = screens.value.copy(phase = Phase.STOPPING)
            }, delete = {
                assertTrue(screens.value.idle)
                deleted++
                screens.value = Screen()
                true
            }))
        }
        delay(30)
        assertEquals(1, stopped)
        assertEquals(0, deleted)
        screens.value = screens.value.copy(phase = Phase.OFFLINE)
        job.join()
        assertEquals(1, deleted)
        assertEquals(Screen(), screens.value)
    }

    @Test fun disconnectAndForgetWaitsWithoutRestoppingWhenAlreadyStopping() = runBlocking {
        val screens = MutableStateFlow(Screen(phase = Phase.STOPPING, name = "pixel-9"))
        var stopped = 0
        var deleted = 0
        val job = launch {
            assertFalse(disconnectAndForget(screens, stop = { stopped++ }, delete = { deleted++; false }))
        }
        delay(30)
        assertEquals(0, stopped)
        assertEquals(0, deleted)
        screens.value = screens.value.copy(phase = Phase.ERROR, code = "node_removed")
        job.join()
        assertEquals(0, stopped)
        assertEquals(1, deleted)
    }

    @Test fun scannerFailureUsesUnavailableMessageInsteadOfPermissionMessage() {
        assertEquals(R.string.camera_unavailable, scanProblem(ScanResult.Unavailable))
        assertNotEquals(R.string.camera, scanProblem(ScanResult.Unavailable))
        assertEquals(R.string.invalid, scanProblem(ScanResult.Decoded("not-a-key")))
        assertNull(scanProblem(ScanResult.Decoded("  latchet1.payload  ")))
        assertNull(scanProblem(ScanResult.Decoded("latchet1_token")))
    }

    @Test fun openSettingsActionOnlyAppearsForCameraPermissionDenial() {
        assertTrue(showCameraSettings(R.string.camera))
        assertFalse(showCameraSettings(R.string.camera_unavailable))
        assertFalse(showCameraSettings(R.string.denied))
        assertFalse(showCameraSettings(null))
    }

    @Test fun tilePresentationCoversEveryPhase() {
        assertEquals(
            TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_setup),
            tilePresentation(Screen(phase = Phase.OFFLINE), enrolled = false, savedName = null, savedSuffix = null),
        )
        assertEquals(
            TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_offline),
            tilePresentation(Screen(phase = Phase.OFFLINE), enrolled = true, savedName = "Studio", savedSuffix = "studio-2"),
        )
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleRes = R.string.tile_connecting),
            tilePresentation(Screen(phase = Phase.CONNECTING), enrolled = true, savedName = "Studio", savedSuffix = null),
        )
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleText = "Studio"),
            tilePresentation(Screen(phase = Phase.CONNECTED, network = "Studio", suffix = "studio-2"), enrolled = true, savedName = null, savedSuffix = null),
        )
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleText = "studio-2"),
            tilePresentation(Screen(phase = Phase.CONNECTED), enrolled = true, savedName = null, savedSuffix = "studio-2"),
        )
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleRes = R.string.tile_connected),
            tilePresentation(Screen(phase = Phase.CONNECTED), enrolled = true, savedName = null, savedSuffix = null),
        )
        assertEquals(
            TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_stopping),
            tilePresentation(Screen(phase = Phase.STOPPING), enrolled = true, savedName = "Studio", savedSuffix = null),
        )
        assertEquals(
            TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_error),
            tilePresentation(Screen(phase = Phase.ERROR, code = "timeout"), enrolled = true, savedName = "Studio", savedSuffix = null),
        )
    }

    @Test fun tileClickActionRespectsPhaseEnrollmentAndConsent() {
        assertEquals(TileAction.STOP, tileClickAction(Screen(phase = Phase.CONNECTED), enrolled = true, vpnConsented = true))
        assertEquals(TileAction.STOP, tileClickAction(Screen(phase = Phase.CONNECTING), enrolled = true, vpnConsented = false))
        assertEquals(TileAction.NONE, tileClickAction(Screen(phase = Phase.STOPPING), enrolled = true, vpnConsented = true))
        assertEquals(TileAction.START, tileClickAction(Screen(phase = Phase.OFFLINE), enrolled = true, vpnConsented = true))
        assertEquals(TileAction.START, tileClickAction(Screen(phase = Phase.ERROR), enrolled = true, vpnConsented = true))
        assertEquals(TileAction.OPEN_APP, tileClickAction(Screen(phase = Phase.OFFLINE), enrolled = false, vpnConsented = true))
        assertEquals(TileAction.OPEN_APP, tileClickAction(Screen(phase = Phase.OFFLINE), enrolled = true, vpnConsented = false))
        assertEquals(TileAction.OPEN_APP, tileClickAction(Screen(phase = Phase.ERROR), enrolled = false, vpnConsented = false))
    }

    @Test fun tilePresentationReflectsBlockedExitAndMissingConsent() {
        fun peer(name: String, online: Boolean) = PeerStatus(Peer(name = name, key = name, ip6 = "", tags = emptyList()), online, null, null)
        val through = Screen(
            phase = Phase.CONNECTED,
            network = "Studio",
            exits = listOf("gw1"),
            exiting = true,
            peers = listOf(peer("gw1", true)),
        )
        val unreachable = through.copy(peers = listOf(peer("gw1", false)))
        val missing = Screen(phase = Phase.CONNECTED, network = "Studio", exits = emptyList(), exiting = true)

        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleText = "Studio"),
            tilePresentation(through, enrolled = true, savedName = null, savedSuffix = null, vpnConsented = true, exitWanted = true),
        )
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleRes = R.string.tile_exit_blocked),
            tilePresentation(unreachable, enrolled = true, savedName = null, savedSuffix = null, vpnConsented = true, exitWanted = true),
        )
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleRes = R.string.tile_exit_blocked),
            tilePresentation(missing, enrolled = true, savedName = null, savedSuffix = null, vpnConsented = true, exitWanted = true),
        )
        // Turning off the exit node restores normal connected tile presentation without disconnecting VPN.
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleText = "Studio"),
            tilePresentation(unreachable.copy(exiting = false), enrolled = true, savedName = null, savedSuffix = null, vpnConsented = true, exitWanted = false),
        )
        assertEquals(
            TilePresentation(TileStatus.ACTIVE, subtitleText = "Studio"),
            tilePresentation(missing.copy(exiting = false), enrolled = true, savedName = null, savedSuffix = null, vpnConsented = true, exitWanted = false),
        )
        // Missing VPN consent on an enrolled offline device shows the permission prompt subtitle.
        assertEquals(
            TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_permission),
            tilePresentation(Screen(phase = Phase.OFFLINE), enrolled = true, savedName = "Studio", savedSuffix = null, vpnConsented = false),
        )
        assertEquals(
            TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_setup),
            tilePresentation(Screen(phase = Phase.OFFLINE), enrolled = false, savedName = null, savedSuffix = null, vpnConsented = false),
        )
    }

    @Test fun tileClickActionHandlesTerminalErrorsAndBlockedExit() {
        fun peer(name: String, online: Boolean) = PeerStatus(Peer(name = name, key = name, ip6 = "", tags = emptyList()), online, null, null)
        val through = Screen(
            phase = Phase.CONNECTED,
            exits = listOf("gw1"),
            exiting = true,
            peers = listOf(peer("gw1", true)),
        )
        val unreachable = through.copy(peers = listOf(peer("gw1", false)))
        val missing = Screen(phase = Phase.CONNECTED, exits = emptyList(), exiting = true)

        assertEquals(TileAction.OPEN_APP, tileClickAction(Screen(phase = Phase.ERROR, code = "node_removed"), enrolled = true, vpnConsented = true))
        assertEquals(TileAction.OPEN_APP, tileClickAction(Screen(phase = Phase.ERROR, code = "node_expired"), enrolled = true, vpnConsented = true))
        assertEquals(TileAction.START, tileClickAction(Screen(phase = Phase.ERROR, code = "timeout"), enrolled = true, vpnConsented = true))

        // When the exit node is unavailable, the VPN is still on, so the tile can turn it off.
        assertEquals(TileAction.STOP, tileClickAction(through, enrolled = true, vpnConsented = true))
        assertEquals(TileAction.STOP, tileClickAction(unreachable, enrolled = true, vpnConsented = true))
        assertEquals(TileAction.STOP, tileClickAction(missing, enrolled = true, vpnConsented = true))
    }

    @Test fun freshProcessWithSavedNetworkShowsOfflineTileAndStartsOnTap() {
        val dir = Files.createTempDirectory("latchet-fresh-tile-test").toFile()
        try {
            File(dir, "node.key").writeBytes(ByteArray(32))
            File(dir, "state.json").writeText("{}")

            val screen = Connection.screen.value
            assertEquals(Screen(), screen)
            assertEquals(Phase.OFFLINE, screen.phase)
            assertTrue(hasEnrolledNode(dir))

            val presentation = tilePresentation(
                screen = screen,
                enrolled = hasEnrolledNode(dir),
                savedName = "Studio",
                savedSuffix = "studio-2",
            )
            assertEquals(TilePresentation(TileStatus.INACTIVE, subtitleRes = R.string.tile_offline), presentation)
            assertEquals(TileAction.START, tileClickAction(screen, enrolled = hasEnrolledNode(dir), vpnConsented = true))
            assertEquals(TileAction.OPEN_APP, tileClickAction(screen, enrolled = hasEnrolledNode(dir), vpnConsented = false))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun hasEnrolledNodeRequiresBothStateAndKeyFiles() {
        val dir = Files.createTempDirectory("latchet-node-test").toFile()
        try {
            assertFalse(hasEnrolledNode(File(dir, "missing")))
            assertFalse(hasEnrolledNode(dir))
            File(dir, "node.key").writeBytes(ByteArray(32))
            assertFalse(hasEnrolledNode(dir))
            File(dir, "state.json").writeText("{}")
            assertTrue(hasEnrolledNode(dir))
            File(dir, "node.key").delete()
            assertFalse(hasEnrolledNode(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun clipboardJoinKeyInputIgnoresEmptyAndCapsLength() {
        assertNull(joinKeyClipboardInput(null))
        assertNull(joinKeyClipboardInput(""))
        assertEquals("latchet1.abc", joinKeyClipboardInput("latchet1.abc"))
        val huge = "a".repeat(MAX_JOIN_KEY_INPUT + 100)
        assertEquals(MAX_JOIN_KEY_INPUT, joinKeyClipboardInput(huge)?.length)
    }

    @Test fun summarizeNetworksPrefersValidatedUplinkAndCapturesPrivateDns() {
        assertEquals(NetworkSnapshot(), summarizeNetworks(emptyList()))

        val unvalidatedWifi = ObservedNetwork(kind = "wifi", validated = false, privateDnsServer = "dns.example")
        val validatedCell = ObservedNetwork(kind = "cellular", validated = true, privateDnsServer = null)
        assertEquals(
            NetworkSnapshot(kind = "cellular", validated = true, privateDnsServer = "dns.example"),
            summarizeNetworks(listOf(unvalidatedWifi, validatedCell)),
        )

        val blankDns = ObservedNetwork(kind = "wifi", validated = true, privateDnsServer = "   ")
        assertEquals(
            NetworkSnapshot(kind = "wifi", validated = true, privateDnsServer = null),
            summarizeNetworks(listOf(blankDns)),
        )
    }

    @Test fun peerTagsExtractsSortedDistinctNonBlankTags() {
        fun status(name: String, tags: List<String>) = PeerStatus(
            peer = Peer(key = name, name = name, ip6 = "", tags = tags),
            online = true,
            path = "direct",
            rttMs = 10,
        )
        assertEquals(emptyList<String>(), peerTags(emptyList()))
        assertEquals(emptyList<String>(), peerTags(listOf(status("a", emptyList()), status("b", listOf("", "  ")))))
        assertEquals(
            listOf("db", "prod", "Staging"),
            peerTags(listOf(
                status("a", listOf("Staging", "prod", "")),
                status("b", listOf("db", "prod", "  ")),
            )),
        )
    }

    @Test fun filterPeersMatchesNameIp6AndTagsCaseInsensitivelyAndPreservesSort() {
        fun status(
            name: String,
            ip6: String,
            tags: List<String> = emptyList(),
            online: Boolean = true,
            paused: Boolean = false,
        ) = PeerStatus(
            peer = Peer(key = name, name = name, ip6 = ip6, tags = tags),
            online = online,
            path = if (online) "direct" else null,
            rttMs = if (online) 12 else null,
            paused = paused,
        )

        val peers = listOf(
            status("zeta-db", "fd7a:115c::20", listOf("prod", "db"), online = false),
            status("prod-api-02", "fd7a:115c::12", listOf("prod"), online = true),
            status("prod-api-01", "fd7a:115c::11", listOf("prod", "edge"), online = true),
            status("staging-web", "fd7a:115c::30", listOf("staging"), online = false, paused = true),
            status("alpha-paused", "fd7a:115c::40", listOf("prod"), online = true, paused = true),
        )

        // Unfiltered: online first, then alphabetical by name.
        val unfiltered = filterPeers(peers, PeerFilter())
        assertFalse(unfiltered.hasActiveFilters)
        assertEquals(5, unfiltered.totalCount)
        assertEquals(2, unfiltered.onlineCount)
        assertEquals(listOf("db", "edge", "prod", "staging"), unfiltered.availableTags)
        assertEquals(
            listOf("alpha-paused", "prod-api-01", "prod-api-02", "staging-web", "zeta-db"),
            unfiltered.peers.map { it.peer.name },
        )

        // Substring match on name (case-insensitive, trimmed).
        val byName = filterPeers(peers, PeerFilter(query = "  API-0  "))
        assertTrue(byName.hasActiveFilters)
        assertEquals(listOf("prod-api-01", "prod-api-02"), byName.peers.map { it.peer.name })

        // Substring match on IPv6 address (case-insensitive).
        val byIp6 = filterPeers(peers, PeerFilter(query = "FD7A:115C::20"))
        assertTrue(byIp6.hasActiveFilters)
        assertEquals(listOf("zeta-db"), byIp6.peers.map { it.peer.name })

        // Substring match on tags (case-insensitive).
        val byTagQuery = filterPeers(peers, PeerFilter(query = "STAG"))
        assertTrue(byTagQuery.hasActiveFilters)
        assertEquals(listOf("staging-web"), byTagQuery.peers.map { it.peer.name })

        // Online-only hides offline and paused peers.
        val onlineOnly = filterPeers(peers, PeerFilter(onlineOnly = true))
        assertTrue(onlineOnly.hasActiveFilters)
        assertEquals(listOf("prod-api-01", "prod-api-02"), onlineOnly.peers.map { it.peer.name })

        // Multi-tag filtering requires all selected tags.
        val multiTag = filterPeers(peers, PeerFilter(selectedTags = setOf("prod", "db")))
        assertTrue(multiTag.hasActiveFilters)
        assertEquals(setOf("prod", "db"), multiTag.activeTags)
        assertEquals(listOf("zeta-db"), multiTag.peers.map { it.peer.name })

        // Combining filters can produce an empty result while keeping totalCount.
        val emptyResult = filterPeers(peers, PeerFilter(onlineOnly = true, selectedTags = setOf("prod", "db")))
        assertTrue(emptyResult.hasActiveFilters)
        assertEquals(5, emptyResult.totalCount)
        assertTrue(emptyResult.peers.isEmpty())

        // Stale selected tags not present in peers are ignored.
        val staleOnly = filterPeers(peers, PeerFilter(selectedTags = setOf("removed-tag")))
        assertFalse(staleOnly.hasActiveFilters)
        assertEquals(emptySet<String>(), staleOnly.activeTags)
        assertEquals(5, staleOnly.peers.size)

        val mixedStaleAndValid = filterPeers(peers, PeerFilter(selectedTags = setOf("removed-tag", "edge")))
        assertTrue(mixedStaleAndValid.hasActiveFilters)
        assertEquals(setOf("edge"), mixedStaleAndValid.activeTags)
        assertEquals(listOf("prod-api-01"), mixedStaleAndValid.peers.map { it.peer.name })

        // Whitespace-only query does not count as an active filter.
        val whitespaceQuery = filterPeers(peers, PeerFilter(query = "   "))
        assertFalse(whitespaceQuery.hasActiveFilters)
        assertEquals(5, whitespaceQuery.peers.size)
    }
}
