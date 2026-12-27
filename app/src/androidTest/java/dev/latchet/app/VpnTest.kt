package dev.latchet.app

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.ByteArrayOutputStream

class VpnTest {
    private fun startVpn(context: Context) {
        assertNull(VpnService.prepare(context))
        val file = File(context.noBackupFilesDir, "lab-key")
        if (file.exists()) {
            Connection.key = file.readText().trim()
            file.delete()
        }
        context.startForegroundService(Intent(context, Tunnel::class.java))
    }

    private fun stopVpn(context: Context) {
        context.startService(Intent(context, Tunnel::class.java).setAction("stop"))
        runBlocking { withTimeout(10000) { Connection.screen.first { it.phase == Phase.OFFLINE } } }
    }

    @Test fun anotherUidCanResolveAndEchoOnlyWhileConnected() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val prefs = context.networkPrefs()
        writeExitSelection(prefs, ExitSelection.None)
        startVpn(context)
        try {
            val screen = runBlocking {
                withTimeout(60000) {
                    Connection.screen.first {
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
                        Connection.screen.first { it.phase == Phase.CONNECTED || it.phase == Phase.ERROR }.phase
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
        writeExitSelection(prefs, ExitSelection.None)
        startVpn(context)
        try {
            val screen = runBlocking {
                withTimeout(60000) {
                    Connection.screen.first {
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
            assertFalse(applyExit(ExitSelection.Pinned("not-a-key", "bad")))
            assertFalse(applyExit(ExitSelection.Pinned(router.peer.name, router.peer.name)))
            assertEquals(ExitSelection.None, readExitSelection(prefs))

            val chosen = ExitSelection.Pinned(key, router.peer.name)
            assertTrue(applyExit(chosen))
            val exiting = runBlocking {
                withTimeout(30000) {
                    Connection.screen.first { (it.phase == Phase.CONNECTED && it.exiting) || it.phase == Phase.ERROR }
                }
            }
            assertEquals(Phase.CONNECTED, exiting.phase)
            assertTrue(exiting.exiting)
            assertEquals(chosen, readExitSelection(prefs))

            // A malformed key while pinned must still return false and keep the existing choice.
            assertFalse(checkNotNull(Connection.applyExit)(ExitSelection.Pinned("not-a-key", "bad")))
            assertEquals(chosen, readExitSelection(prefs))

            // Reconnect and verify the pinned choice is re-applied through the real library.
            stopVpn(context)
            startVpn(context)
            val reconnected = runBlocking {
                withTimeout(60000) {
                    Connection.screen.first { (it.phase == Phase.CONNECTED && it.exiting) || it.phase == Phase.ERROR }
                }
            }
            assertEquals(Phase.CONNECTED, reconnected.phase)
            assertTrue(reconnected.exiting)
            assertEquals(chosen, readExitSelection(prefs))

            // Clearing the exit choice through the real library succeeds.
            assertTrue(checkNotNull(Connection.applyExit)(ExitSelection.None))
            assertEquals(ExitSelection.None, readExitSelection(prefs))
        } finally {
            stopVpn(context)
            writeExitSelection(prefs, ExitSelection.None)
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
        val nodeDir = File(context.noBackupFilesDir, "node")
        // Ensure the device is enrolled before testing system Always-on start without a join key.
        if (!hasEnrolledNode(nodeDir)) {
            startVpn(context)
            val enrolled = runBlocking {
                withTimeout(60000) {
                    Connection.screen.first { it.phase == Phase.CONNECTED || it.phase == Phase.ERROR }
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
                    Connection.screen.first {
                        (it.phase == Phase.CONNECTING && it.alwaysOn && it.code != null) ||
                            it.phase == Phase.ERROR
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
                    Connection.screen.first { it.phase == Phase.CONNECTED || it.phase == Phase.ERROR }
                }
            }
            assertEquals(Phase.CONNECTED, connected.phase)
            assertTrue(connected.alwaysOn)
            assertTrue(VpnService().isAlwaysOn)

            // Stopping the VPN while Always-on is enabled keeps Always-on state accurate.
            stopVpn(context)
            assertTrue(isAlwaysOnConfigured(context))
            assertTrue(Connection.screen.value.alwaysOn)
        } finally {
            runShell("cmd connectivity airplane-mode disable")
            runShell("svc wifi enable")
            runShell("svc data enable")
            runCatching { setAlwaysOnInSettings(context, device, enabled = false) }
            runCatching { stopVpn(context) }
        }
    }
}
