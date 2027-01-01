package com.fantasyidler

import android.app.Activity
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File

/** Debug builds only. Keep the last exception locally without save data or exception messages. */
class DebugLauncherActivity : Activity() {
    override fun onResume() {
        super.onResume()
        val report = File(noBackupFilesDir, "last-debug-crash.txt")
        val trace = runCatching { report.readText() }.getOrNull()
        val details = listOfNotNull(trace, lastExit()).joinToString("\n\n").ifBlank {
            "Android API ${Build.VERSION.SDK_INT} • No crash recorded yet."
        }
        val screen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 90, 32, 64)
        }
        screen.addView(TextView(this).apply {
            text = "Idle Fantasy Fast • Startup diagnostics"
            textSize = 20f
        })
        screen.addView(Button(this).apply {
            text = "Copy crash details"
            setOnClickListener {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Crash", details))
                text = "Copied"
            }
        })
        screen.addView(Button(this).apply {
            text = "Start game"
            setOnClickListener { report.delete(); launchGame() }
        })
        screen.addView(ScrollView(this).apply {
            addView(TextView(context).apply { text = details; setTextIsSelectable(true) })
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(screen)
    }

    private fun launchGame() {
        startActivity(Intent().setClassName(this, "com.fantasyidler.MainActivity").addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))

    }

    private fun lastExit(): String? {
        if (Build.VERSION.SDK_INT < 30) return null
        return runCatching {
            val info = getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(packageName, 0, 10)
                .firstOrNull { it.processName == packageName } ?: return null
            val reason = when (info.reason) {
                ApplicationExitInfo.REASON_CRASH -> "Java crash"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native crash"
                ApplicationExitInfo.REASON_ANR -> "App stopped responding"
                ApplicationExitInfo.REASON_LOW_MEMORY -> "Low memory"
                else -> "Reason ${info.reason}"
            }
            "Android API ${Build.VERSION.SDK_INT} • Last game exit: $reason (status ${info.status})"
        }.getOrNull()
    }

    companion object {

        internal fun formatCrash(error: Throwable) = buildString {
            appendLine("Android API ${Build.VERSION.SDK_INT}")
            for (cause in generateSequence(error) { it.cause }.take(8).toList().asReversed()) {
                appendLine(cause.javaClass.name)
                cause.stackTrace.take(24).forEach { appendLine("  at $it") }
            }
        }
    }
}
