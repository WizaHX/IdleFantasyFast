package com.fantasyidler

import android.os.Looper
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.time.Duration
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = FantasyIdlerApp::class)
class StartupTest {
    @Test
    fun launchDebugActivity() {
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            controller.setup()
            repeat(30) {
                Thread.sleep(30)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            }
            check(!controller.get().isFinishing)
        }
    }

    @Test
    fun launcherShowsPreviousCrashBeforeRetryingGame() {
        Robolectric.buildActivity(DebugLauncherActivity::class.java).use { controller ->
            val activity = controller.get()
            val report = File(activity.noBackupFilesDir, "last-debug-crash.txt")
            val trace = DebugLauncherActivity.formatCrash(IllegalArgumentException("private save data"))
            assertTrue(trace.contains("IllegalArgumentException") && !trace.contains("private save data"))
            report.writeText(trace)
            try {
                controller.setup()
                check(!activity.isFinishing)
            } finally {
                report.delete()
            }
        }
    }

    @Test
    fun launcherWaitsForStartBeforeOpeningGame() {
        Robolectric.buildActivity(DebugLauncherActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            check(shadowOf(activity).nextStartedActivity == null)
            val root = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
            val screen = root.getChildAt(0) as android.widget.LinearLayout
            screen.getChildAt(2).performClick()
            assertEquals(MainActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
        }
    }
}
