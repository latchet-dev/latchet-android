package dev.latchet.app

import android.content.Context
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.io.File

class ForgetTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)

    private fun click(id: Int) =
        checkNotNull(device.wait(Until.findObject(By.text(context.getString(id))), 15000)).click()

    @Test fun forgettingWhileDisconnectedReturnsToTheStartPage() {
        val prefs = context.getSharedPreferences("network", Context.MODE_PRIVATE)
        assumeFalse("a real network is saved on this device", prefs.contains("name"))
        val node = File(context.noBackupFilesDir, "node")
        node.mkdirs()
        prefs.edit().putString("name", "forget-test").putString("displayName", "forget-net").commit()
        val activity = instrumentation.startActivitySync(
            Intent(context, Main::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            assertNotNull(device.wait(Until.findObject(By.textContains("forget-net")), 15000))
            checkNotNull(device.findObject(By.desc(context.getString(R.string.more)))).click()
            click(R.string.forget)
            assertNotNull(device.wait(Until.findObject(By.text(context.getString(R.string.forget_title))), 15000))
            click(R.string.forget)
            assertNotNull(device.wait(Until.findObject(By.text(context.getString(R.string.scan))), 15000))
            assertFalse(prefs.contains("name"))
            assertFalse(node.exists())
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }
}
