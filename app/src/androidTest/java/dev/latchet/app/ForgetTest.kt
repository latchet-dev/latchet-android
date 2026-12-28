package dev.latchet.app

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Test

class ForgetTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)

    private fun click(id: Int) =
        checkNotNull(device.wait(Until.findObject(By.text(context.getString(id))), 15000)).click()

    @Test fun forgettingWhileDisconnectedReturnsToTheStartPage() {
        val prefs = context.networkPrefs()
        assumeFalse("a real network is saved on this device", savedNetworks(prefs).isNotEmpty())
        val node = networkDir(context.noBackupFilesDir, FIRST_NETWORK)
        node.mkdirs()
        prefs.edit().putString(PREF_NAME, "forget-test").putString(PREF_DISPLAY_NAME, "forget-net").commit()
        val activity = instrumentation.startActivitySync(
            Intent(context, Main::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            assertNotNull(device.wait(Until.findObject(By.textContains("forget-net")), 15000))
            checkNotNull(device.findObject(By.desc(context.getString(R.string.more)))).click()
            click(R.string.forget)
            assertNotNull(device.wait(Until.findObject(By.text(context.getString(R.string.forget_title))), 15000))
            click(R.string.forget)
            assertNotNull(device.wait(Until.findObject(By.text(context.getString(R.string.scan))), 15000))
            assertTrue(savedNetworks(prefs).isEmpty())
            assertFalse(node.exists())
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test fun forgettingOneOfTwoNetworksKeepsTheOther() {
        val prefs = context.networkPrefs()
        assumeFalse("a real network is saved on this device", savedNetworks(prefs).isNotEmpty())
        val networks = listOf(
            SavedNetwork(FIRST_NETWORK, "forget-test", "first-net"),
            SavedNetwork("2", "forget-test", "second-net"),
        )
        val dirs = networks.map { networkDir(context.noBackupFilesDir, it.id) }
        dirs.forEach { it.mkdirs() }
        networks.forEach { saveNetwork(prefs, it) }
        val activity = instrumentation.startActivitySync(
            Intent(context, Main::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            checkNotNull(device.wait(Until.findObject(By.text("first-net")), 15000)).click()
            checkNotNull(device.wait(Until.findObject(By.desc(context.getString(R.string.more))), 15000)).click()
            click(R.string.forget)
            val title = context.getString(R.string.forget_title_named, "first-net")
            assertNotNull(device.wait(Until.findObject(By.text(title)), 15000))
            click(R.string.forget)
            // The other network is now the only one, so the home page is about it.
            assertNotNull(device.wait(Until.findObject(By.desc(context.getString(R.string.more))), 15000))
            assertNotNull(device.wait(Until.findObject(By.text("second-net")), 15000))
            assertEquals(listOf("2"), savedNetworks(prefs).map { it.id })
            assertEquals(listOf(false, true), dirs.map { it.exists() })
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            dirs.forEach { it.deleteRecursively() }
            networks.forEach { removeNetwork(prefs, it.id) }
        }
    }
}
