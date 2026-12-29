package dev.latchet.app

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import java.io.File
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress

// The first test needs both keys and puts them back for the others.
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class VpnTest {
    private fun startVpn(context: Context) {
        assertNull(VpnService.prepare(context))
        val file = File(context.noBackupFilesDir, "lab-key")
        if (file.exists()) {
            Connection.join = PendingJoin(file.readText().trim())
            file.delete()
        }
        context.startForegroundService(Intent(context, Tunnel::class.java))
    }

    private fun on(selection: ExitSelection) = ExitChoice(FIRST_NETWORK, selection)

    /** The state of one network, or of the VPN while that network is not on it. */
    private val screens = Connection.vpn.map { vpn ->
        vpn.networks.firstOrNull { it.id == FIRST_NETWORK } ?: Screen(vpn.phase, code = vpn.code)
    }

    private fun stopVpn(context: Context) {
        context.startService(Intent(context, Tunnel::class.java).setAction("stop"))
        runBlocking { withTimeout(10000) { Connection.vpn.first { it.phase == Phase.OFFLINE } } }
    }

    @Test fun anotherUidCanResolveAndEchoOnlyWhileConnected() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val prefs = context.networkPrefs()
        writeExitChoice(prefs, ExitChoice())
        startVpn(context)
        try {
            val screen = runBlocking {
                withTimeout(60000) {
                    screens.first {
                        (it.phase == Phase.CONNECTED && exitPeer(it, "rustecho")?.peer?.ip6?.isNotBlank() == true) ||
                            it.phase == Phase.ERROR
                    }
                }
            }
            assertEquals(Phase.CONNECTED, screen.phase)
            val name = "rustecho." + screen.suffix.trim('.')
            require(name.matches(Regex("[A-Za-z0-9.-]+")))
            val ip6 = checkNotNull(exitPeer(screen, "rustecho")).peer.ip6
            require(ip6.matches(Regex("[0-9a-fA-F:]+")))
            // The VPN excludes Latchet's own UID. Shell is an independent client.
            val shell = instrumentation.uiAutomation
            // establish() returns before Android publishes the new DNS server.
            var dns = ""
            runBlocking {
                withTimeout(20000) {
                    while (true) {
                        val fd = shell.executeShellCommand("dumpsys connectivity")
                        val ready = ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().useLines { lines ->
                            lines.firstOrNull { "VPN CONNECTED" in it && "Domains: ${screen.suffix}" in it }
                        }
                        if (ready != null) {
                            dns = ready.substringAfter("DnsAddresses: [ /").substringBefore(" ")
                            break
                        }
                        delay(250)
                    }
                }
            }
            require(dns.matches(Regex("[0-9.]+")))
            // Private DNS answers A records only; private AAAA queries get an empty answer.
            for ((type, count) in listOf(1 to 1, 28 to 0)) {
                val query = ByteArrayOutputStream().apply {
                    write(byteArrayOf(1, 2, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                    for (label in name.split('.')) {
                        write(label.length)
                        write(label.toByteArray())
                    }
                    write(byteArrayOf(0, 0, type.toByte(), 0, 1))
                }.toByteArray()
                val (reply, request) = shell.executeShellCommandRw("timeout 15 nc -w 10 $dns 53")
                DataOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(request)).use { stream ->
                    stream.writeShort(query.size)
                    stream.write(query)
                    stream.flush()
                    DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(reply)).use {
                        val length = it.readUnsignedShort()
                        assertTrue(length >= query.size)
                        assertEquals(258, it.readUnsignedShort())
                        assertEquals(0, it.readUnsignedShort() and 15)
                        assertEquals(1, it.readUnsignedShort())
                        assertEquals(count, it.readUnsignedShort())
                    }
                }
            }
            val (output, input) = shell.executeShellCommandRw("timeout 15 nc -w 10 $name 9100")
            ParcelFileDescriptor.AutoCloseOutputStream(input).use { it.write("hello\n".toByteArray()) }
            val echo = ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().use { it.readLine() }
            assertEquals("hello", echo)
            val (output6, input6) = shell.executeShellCommandRw("timeout 15 nc -w 10 $ip6 9100")
            ParcelFileDescriptor.AutoCloseOutputStream(input6).use { it.write("hello6\n".toByteArray()) }
            val echo6 = ParcelFileDescriptor.AutoCloseInputStream(output6).bufferedReader().use { it.readLine() }
            assertEquals("hello6", echo6)
            // Public names are resolved via UDP REFUSED forwarding through the native output filter.
            val resolved = ParcelFileDescriptor.AutoCloseInputStream(
                shell.executeShellCommand("timeout 15 ping -c 1 -W 1 dns.google")
            ).bufferedReader().use { it.readLine().orEmpty() }
            assertTrue(
                "expected public DNS resolution over UDP, got: $resolved",
                Regex("""^PING dns\.google \(\d+\.\d+\.\d+\.\d+\)""", RegexOption.IGNORE_CASE).containsMatchIn(resolved),
            )
        } finally {
            stopVpn(context)
        }
    }

    @Test fun reconnectsEachTimeRightAfterDisconnecting() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        repeat(20) { attempt ->
            startVpn(context)
            try {
                val phase = runBlocking {
                    withTimeoutOrNull(20000) {
                        screens.first { it.phase == Phase.CONNECTED || it.phase == Phase.ERROR }.phase
                    }
                }
                assertEquals("attempt $attempt", Phase.CONNECTED, phase)
            } finally {
                stopVpn(context)
            }
        }
    }

    @Test fun exitChoiceByKeySurvivesReconnectAndRejectsMalformedKeys() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.networkPrefs()
        writeExitChoice(prefs, ExitChoice())
        startVpn(context)
        try {
            val screen = runBlocking {
                withTimeout(60000) {
                    screens.first {
                        (it.phase == Phase.CONNECTED && exitPeer(it, "rustecho") != null) || it.phase == Phase.ERROR
                    }
                }
            }
            assertEquals(Phase.CONNECTED, screen.phase)
            val router = checkNotNull(exitPeer(screen, "rustecho"))
            val key = router.peer.key
            assertEquals(64, key.length)

            val applyExit = checkNotNull(Connection.applyExit)
            // A malformed key (e.g. a device name instead of a 64-char hex node key) must fail
            // in the real native library without persisting.
            assertFalse(applyExit(on(ExitSelection.Pinned("not-a-key", "bad"))))
            assertFalse(applyExit(on(ExitSelection.Pinned(router.peer.name, router.peer.name))))
            assertEquals(ExitSelection.None, readExitChoice(prefs).selection)

            val chosen = ExitSelection.Pinned(key, router.peer.name)
            assertTrue(applyExit(on(chosen)))
            val exiting = runBlocking {
                withTimeout(30000) {
                    screens.first { (it.phase == Phase.CONNECTED && it.exiting) || it.phase == Phase.ERROR }
                }
            }
            assertEquals(Phase.CONNECTED, exiting.phase)
            assertTrue(exiting.exiting)
            assertEquals(chosen, readExitChoice(prefs).selection)

            // A malformed key while pinned must still return false and keep the existing choice.
            assertFalse(checkNotNull(Connection.applyExit)(on(ExitSelection.Pinned("not-a-key", "bad"))))
            assertEquals(chosen, readExitChoice(prefs).selection)

            // Reconnect and verify the pinned choice is re-applied through the real library.
            stopVpn(context)
            startVpn(context)
            val reconnected = runBlocking {
                withTimeout(60000) {
                    screens.first { (it.phase == Phase.CONNECTED && it.exiting) || it.phase == Phase.ERROR }
                }
            }
            assertEquals(Phase.CONNECTED, reconnected.phase)
            assertTrue(reconnected.exiting)
            assertEquals(chosen, readExitChoice(prefs).selection)

            // Clearing the exit choice through the real library succeeds.
            assertTrue(checkNotNull(Connection.applyExit)(ExitChoice()))
            assertEquals(ExitSelection.None, readExitChoice(prefs).selection)
        } finally {
            stopVpn(context)
            writeExitChoice(prefs, ExitChoice())
        }
    }

    /** Sends a line through the VPN as another app would, and returns the answer. */
    private fun echo(name: String, text: String): String? {
        require(name.matches(Regex("[A-Za-z0-9.-]+")))
        val shell = InstrumentationRegistry.getInstrumentation().uiAutomation
        val (output, input) = shell.executeShellCommandRw("timeout 15 nc -w 10 $name 9100")
        ParcelFileDescriptor.AutoCloseOutputStream(input).use { it.write("$text\n".toByteArray()) }
        return ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().use { it.readLine() }
    }

    private fun eventuallyEcho(name: String) = runBlocking {
        // establish() returns before Android publishes the new DNS server.
        withTimeout(30000) { while (echo(name, "hello") != "hello") delay(500) }
    }

    /** A connection that went through the exit node must not go on outside the VPN. */
    @Test fun turningTheExitNodeOffEndsItsOpenConnections() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.networkPrefs()
        writeExitChoice(prefs, ExitChoice())
        startVpn(context)
        try {
            fun waitFor(done: (Screen) -> Boolean) = runBlocking {
                withTimeout(60000) { screens.first { it.phase == Phase.ERROR || done(it) } }
            }.also { assertEquals(Phase.CONNECTED, it.phase) }
            waitFor { it.phase == Phase.CONNECTED && exitPeer(it, "rustecho") != null }
            assertTrue(checkNotNull(Connection.applyExit)(on(ExitSelection.Auto)))
            waitFor { it.phase == Phase.CONNECTED && it.exiting }
            waitForSystem("the exit routes") { "1.0.0.0/8 -> " in it }

            val shell = InstrumentationRegistry.getInstrumentation().uiAutomation
            val (output, input) = shell.executeShellCommandRw("timeout 45 nc -w 10 1.1.1.1 80")
            val request = ParcelFileDescriptor.AutoCloseOutputStream(input)
            val answer = ParcelFileDescriptor.AutoCloseInputStream(output)
            try {
                request.write("HEAD / HTTP/1.1\r\nHost: 1.1.1.1\r\n\r\n".toByteArray())
                request.flush()
                // Reading would wait for ever without an answer: the output ends only after the input is closed.
                val ready = StructPollfd().apply { fd = output.fileDescriptor; events = OsConstants.POLLIN.toShort() }
                assertEquals("no answer through the exit node", 1, Os.poll(arrayOf(ready), 20000))
                assertEquals('H'.code, answer.read())
                assertTrue(runShell("pgrep -f 1.1.1.1").isNotBlank())

                assertTrue(checkNotNull(Connection.applyExit)(ExitChoice()))
                // nc ends with its connection, and by itself only after 10 seconds without data. The end of its
                // output cannot tell: Android reports that only once the input is closed as well.
                runBlocking {
                    checkNotNull(withTimeoutOrNull(5000) {
                        while (runShell("pgrep -f 1.1.1.1").isNotBlank()) delay(200)
                    }) { "still open" }
                }
            } finally {
                request.close()
                answer.close()
            }
        } finally {
            stopVpn(context)
            writeExitChoice(prefs, ExitChoice())
        }
    }

    /** Sends the node saved in [dir] to a port where no server is, or back. */
    private fun move(dir: File, from: String, to: String) {
        val state = File(dir, "state.json")
        val text = state.readText()
        assertTrue(text, from in text)
        state.writeText(text.replace(from, to))
    }

    /** The IPv6 route of the network that [ip6] is in, as the system lists it. */
    private fun route(ip6: String) =
        InetAddress.getByAddress(InetAddress.getByName(ip6).address.copyOf(6).copyOf(16)).hostAddress + "/48 -> "

    /** Waits until the system has what [done] looks for in the description of the VPN. */
    private fun waitForSystem(what: String, done: (String) -> Boolean) = runBlocking {
        val shell = InstrumentationRegistry.getInstrumentation().uiAutomation
        checkNotNull(withTimeoutOrNull(20000) {
            while (true) {
                val vpn = ParcelFileDescriptor.AutoCloseInputStream(shell.executeShellCommand("dumpsys connectivity"))
                    .bufferedReader().useLines { lines -> lines.firstOrNull { "VPN CONNECTED" in it }.orEmpty() }
                if (vpn.isNotEmpty() && done(vpn)) break
                delay(250)
            }
        }) { what }
    }

    @Test fun oddItemsInTheDescriptionAreLeftOut() {
        val network = JSONObject("""{"id":"b","suffix":"beta","overlay_v6":"fd99::/48","address_v6":"fd99::1","refused":[
            {"kind":"ipv6","owner":"a"}, {"kind":"route","value":"10.1.0.0/16","owner":null}, {"kind":"new"}, 7, null]}""")
        val refused = refusals(network) { if (it == "a") "Alpha" else null }
        assertEquals(listOf(Refused(null, "Alpha"), Refused("10.1.0.0/16", null)), refused)
        assertEquals(emptyList<Refused>(), refusals(JSONObject()) { null })
        val public = JSONObject("""{"refused":[{"kind":"route","value":"8.0.0.0/7","owner":null,"reason":"exit"}]}""")
        assertEquals(1, refusals(public) { null }.size)
        assertEquals(emptyList<Refused>(), refusals(public, exiting = false) { null })

        // Only the network joined first has short names, and nobody has them while its suffix is not known.
        fun planned(first: String) = vpnInterface(
            JSONObject("""{"address":"100.127.0.1","dns":"100.127.255.53","mtu":1500,"routes":["100.127.0.0/16"]}""")
                .put("networks", JSONArray(listOf(JSONObject(first), network))), exiting = false)
        val known = """"id":"a","overlay_v6":"fd88::/48","suffix":"alpha""""
        assertEquals("alpha", planned("{$known}").search)
        assertNull(planned("""{"id":"a","overlay_v6":"fd88::/48","suffix":null}""").search)
        assertNull(planned("""{$known,"refused":[{"kind":"suffix","value":"alpha","owner":"b"}]}""").search)
        assertEquals(planned("{$known}"), planned("""{$known,"refused":[7],"exit":{"via":["gw"]}}"""))
        assertTrue(Cidr("fd88::", 48) in planned("{$known}").plan.routes)
    }

    private fun config(handle: Long) = JSONObject(Packet.describe(handle))

    /** What the interface of the VPN does with a network whose server does not answer. Needs both lab keys. */
    @Test fun aNetworkThatIsAwayKeepsWhatItHasUntilItIsForgotten() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.networkPrefs()
        val keys = listOf("lab-key", "lab-key-2").map { File(context.noBackupFilesDir, it) }
        assumeTrue("there is no second network", keys.all(File::exists))
        val texts = keys.map(File::readText)
        val key = texts[1].trim()
        keys[1].delete()
        val dirs = listOf(FIRST_NETWORK, "3").map { networkDir(context.noBackupFilesDir, it) }
        // A join that was cut short left this behind.
        val leftover = networkDir(context.noBackupFilesDir, "2").apply { mkdirs() }
        startVpn(context)
        try {
            fun waitFor(what: String, done: (Vpn) -> Boolean) = runBlocking {
                checkNotNull(withTimeoutOrNull(60000) { Connection.vpn.first(done) }) { "$what: ${Connection.vpn.value}" }
            }
            fun connected(vpn: Vpn) = vpn.networks.filter { it.phase == Phase.CONNECTED }.map { it.id }
            waitFor("first") { connected(it) == listOf(FIRST_NETWORK) }
            Connection.join = PendingJoin(key)
            context.startForegroundService(Intent(context, Tunnel::class.java))
            val both = waitFor("both") { connected(it) == listOf(FIRST_NETWORK, "3") }.networks
            assertTrue(leftover.exists())
            runBlocking { withTimeout(5000) { while (!File(dirs[0], "claims.json").exists()) delay(50) } }
            stopVpn(context)

            // Every address the server gave, not only the one in the key.
            val control = checkNotNull(Regex(":\\d{2,5}\"").find(File(dirs[0], "state.json").readText())).value
            val nowhere = ":9\""
            move(dirs[0], control, nowhere)

            // The place is there before any node, and in the order of joining.
            val pipe = ParcelFileDescriptor.createPipe()
            val scratch = File(context.cacheDir, "interface").apply { mkdirs() }
            val handle = Packet.open(scratch.path, pipe[1].fd)
            try {
                dirs.forEach { assertTrue(Packet.reserve(handle, it.path)) }
                assertFalse(Packet.reserve(handle, leftover.path))
                assertEquals(2, config(handle).getJSONArray("networks").length())
                val first = config(handle).getJSONArray("networks").getJSONObject(0).getString("id")
                Packet.release(handle, dirs[1].path)
                assertEquals(first, config(handle).getJSONArray("networks").getJSONObject(0).getString("id"))
                assertEquals(1, config(handle).getJSONArray("networks").length())
            } finally {
                Packet.detach(handle)
                pipe.forEach { it.close() }
                scratch.deleteRecursively()
            }

            // The first network cannot be reached. What is sent to it still goes to the interface.
            startVpn(context)
            // Both ask for some of the same things in a prepared pair of networks, and the first one keeps them.
            waitFor("the other one") { connected(it) == listOf("3") && it.networks[1].refused == both[1].refused }
            assertEquals(listOf(FIRST_NETWORK, "3"), Connection.vpn.value.networks.map { it.id })
            assertNotEquals("hello", echo("rustecho." + both[0].suffix, "hello"))
            waitForSystem("both routes") { vpn -> both.all { route(it.ip6) in vpn } }
            waitForSystem("no short names") { vpn -> both.none { "Domains: ${it.suffix}" in vpn } }

            // The other one is the exit.
            assertTrue(checkNotNull(Connection.applyExit)(ExitChoice("3", ExitSelection.Auto)))
            waitFor("exit") { it.networks[1].exiting }

            // The last network that is connected goes. The VPN stays and holds back what the exit node carried.
            runBlocking { checkNotNull(Connection.leave)("3") }
            dirs[1].deleteRecursively()
            removeNetwork(prefs, "3")
            assertEquals(FORGOTTEN_NETWORK, readExitChoice(prefs).network)
            runBlocking { delay(8000) }
            val left = Connection.vpn.value
            assertEquals(Phase.CONNECTING, left.phase)
            assertEquals(listOf(FIRST_NETWORK), left.networks.map { it.id })
            assertNotNull(Connection.applyExit)

            // Leaving waits for the native call, so nothing comes back afterwards.
            stopVpn(context)
            move(dirs[0], nowhere, control)
            startVpn(context)
            val stopping = Connection.vpn.value
            context.startService(Intent(context, Tunnel::class.java).setAction("stop"))
            runBlocking {
                withTimeout(10000) { Connection.vpn.first { it.idle } }
                withTimeout(40000) { Starting.ended(FIRST_NETWORK) }
            }
            assertNotEquals(Phase.ERROR, stopping.phase)
            assertTrue(dirs[0].deleteRecursively())
            runBlocking { delay(3000) }
            assertFalse(dirs[0].exists())
        } finally {
            stopVpn(context)
            (dirs + leftover).forEach { it.deleteRecursively() }
            savedNetworks(prefs).forEach { removeNetwork(prefs, it.id) }
            keys.zip(texts) { file, text -> file.writeText(text) }
        }
    }

    @Test fun aSecondNetworkJoinsAndLeavesWhileTheFirstStaysConnected() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.noBackupFilesDir, "lab-key-2")
        assumeTrue("there is no second network", file.exists())
        val key = file.readText().trim()
        file.delete()
        startVpn(context)
        try {
            fun waitFor(count: Int) = runBlocking {
                withTimeout(60000) {
                    Connection.vpn.first { vpn ->
                        vpn.phase == Phase.ERROR || vpn.networks.size == count && vpn.networks.all { network ->
                            network.phase == Phase.CONNECTED && exitPeer(network, "rustecho")?.online == true
                        }
                    }
                }.also { assertEquals(Phase.CONNECTED, it.phase) }.networks
            }
            fun name(screen: Screen) = "rustecho." + screen.suffix.trim('.')
            val first = waitFor(1).single()
            eventuallyEcho(name(first))
            val node = Connection.nodes.getValue(first.id)

            Connection.join = PendingJoin(key)
            context.startForegroundService(Intent(context, Tunnel::class.java))
            val both = waitFor(2)
            assertEquals(listOf(FIRST_NETWORK, "2"), both.map { it.id })
            assertNotEquals(both[0].suffix, both[1].suffix)
            assertNotEquals(both[0].ip6, both[1].ip6)
            both.forEach { eventuallyEcho(name(it)) }
            waitForSystem("both routes") { vpn -> both.all { route(it.ip6) in vpn } }
            assertSame(node, Connection.nodes.getValue(first.id))

            // Joining the same network again changes nothing.
            Connection.joinCode.value = null
            Connection.join = PendingJoin(key)
            context.startForegroundService(Intent(context, Tunnel::class.java))
            val refused = runBlocking { withTimeout(60000) { Connection.joinCode.first { it != null } } }
            assertEquals(ALREADY_JOINED, refused)
            assertEquals(2, waitFor(2).size)

            // Both come back with the next start.
            stopVpn(context)
            startVpn(context)
            waitFor(2).forEach { eventuallyEcho(name(it)) }

            runBlocking { checkNotNull(Connection.leave)("2") }
            networkDir(context.noBackupFilesDir, "2").deleteRecursively()
            removeNetwork(context.networkPrefs(), "2")
            assertEquals(first.suffix, waitFor(1).single().suffix)
            eventuallyEcho(name(first))
            assertNotEquals("hello", echo(name(both[1]), "hello"))
            waitForSystem("one route") { vpn -> route(both[0].ip6) in vpn && route(both[1].ip6) !in vpn }
        } finally {
            stopVpn(context)
        }
    }

    private fun runShell(cmd: String): String {
        val fd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
        return ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText() }
    }

    private fun isAlwaysOnConfigured(context: Context): Boolean =
        runShell("settings get secure always_on_vpn_app").trim() == context.packageName

    private fun setAlwaysOnInSettings(context: Context, device: UiDevice, enabled: Boolean) {
        if (isAlwaysOnConfigured(context) == enabled) return
        context.startActivity(
            Intent(Settings.ACTION_VPN_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
        assertNotNull(
            "Latchet should appear in Android VPN settings",
            device.wait(Until.findObject(By.text("Latchet")), 15000),
        )
        val gear = device.wait(Until.findObject(By.res("com.android.settings:id/settings_button")), 5000)
            ?: device.wait(Until.findObject(By.descContains("Settings")), 5000)
        assertNotNull("Expected settings button next to Latchet in VPN settings", gear)
        gear!!.click()
        val toggle = device.wait(Until.findObject(By.textContains("Always-on")), 15000)
        assertNotNull("Expected Always-on VPN toggle in Latchet VPN settings", toggle)
        toggle!!.click()
        runBlocking {
            withTimeout(15000) {
                while (isAlwaysOnConfigured(context) != enabled) {
                    delay(200)
                }
            }
        }
    }

    private fun hasNonVpnInternet(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    }

    @Test fun alwaysOnRetriesWhileServerIsUnreachableAndConnectsWhenItReturns() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val nodeDir = networkDir(context.noBackupFilesDir, FIRST_NETWORK)
        // Ensure the device is enrolled before testing system Always-on start without a join key.
        if (!hasEnrolledNode(nodeDir)) {
            startVpn(context)
            val enrolled = runBlocking {
                withTimeout(60000) {
                    Connection.vpn.first { it.phase == Phase.CONNECTED || it.phase == Phase.ERROR }
                }
            }
            assertEquals(Phase.CONNECTED, enrolled.phase)
            stopVpn(context)
        }
        try {
            // Take the emulator offline so the Latchet server is unreachable when Android starts Always-on.
            runShell("cmd connectivity airplane-mode enable")
            runBlocking {
                withTimeout(15000) {
                    while (hasNonVpnInternet(context)) delay(200)
                }
            }

            // Enable Always-on VPN through Android Settings so the system starts Tunnel itself.
            setAlwaysOnInSettings(context, device, enabled = true)

            // Wait for at least one failed startup attempt; Tunnel must stay CONNECTING instead of stopping in ERROR.
            val retrying = runBlocking {
                withTimeout(45000) {
                    Connection.vpn.first { vpn ->
                        (vpn.phase == Phase.CONNECTING && vpn.alwaysOn && vpn.networks.any { it.lost || it.code != null }) ||
                            vpn.phase == Phase.ERROR
                    }
                }
            }
            assertEquals("Always-on must keep retrying instead of failing to ERROR", Phase.CONNECTING, retrying.phase)
            assertTrue(retrying.alwaysOn)

            // Restore network connectivity and verify Always-on connects automatically.
            runShell("cmd connectivity airplane-mode disable")
            runShell("svc wifi enable")
            runShell("svc data enable")
            val connected = runBlocking {
                withTimeout(60000) {
                    Connection.vpn.first { it.phase == Phase.CONNECTED || it.phase == Phase.ERROR }
                }
            }
            assertEquals(Phase.CONNECTED, connected.phase)
            assertTrue(connected.alwaysOn)
            assertTrue(VpnService().isAlwaysOn)

            // Stopping the VPN clears Always-on/lockdown flags because a stopped service cannot observe them.
            stopVpn(context)
            assertTrue(isAlwaysOnConfigured(context))
            assertFalse(Connection.vpn.value.alwaysOn)
            assertFalse(Connection.vpn.value.lockdown)
        } finally {
            runShell("cmd connectivity airplane-mode disable")
            runShell("svc wifi enable")
            runShell("svc data enable")
            runCatching { setAlwaysOnInSettings(context, device, enabled = false) }
            runCatching { stopVpn(context) }
        }
    }
}
