package dev.latchet.app

import android.content.Intent
import android.os.StrictMode
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class DiagnoseNetworkTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)

    @Test fun openingDiagnoseTriggersNoStrictModeMainThreadViolations() {
        val violations = CopyOnWriteArrayList<String>()
        val previousPolicy = StrictMode.getThreadPolicy()
        instrumentation.runOnMainSync {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectNetwork()
                    .detectCustomSlowCalls()
                    .penaltyListener(context.mainExecutor) { violation ->
                        violations += violation.toString()
                    }
                    .build()
            )
        }
        val activity = instrumentation.startActivitySync(
            Intent(context, Main::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        try {
            val diagnoseMenu = device.wait(Until.findObject(By.desc(context.getString(R.string.more))), 15_000)
            if (diagnoseMenu != null) {
                diagnoseMenu.click()
                val diagnoseItem = device.wait(Until.findObject(By.text(context.getString(R.string.diagnose))), 5_000)
                diagnoseItem?.click()
                assertNotNull(device.wait(Until.findObject(By.text(context.getString(R.string.check_network))), 10_000))
            }
            assertTrue("Unexpected StrictMode violations on main thread: $violations", violations.isEmpty())
        } finally {
            instrumentation.runOnMainSync {
                activity.finish()
                StrictMode.setThreadPolicy(previousPolicy)
            }
        }
    }
}
