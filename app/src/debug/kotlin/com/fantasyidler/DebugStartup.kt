package com.fantasyidler

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import androidx.annotation.RequiresApi
import java.io.File

// Keep the report UI independent of the game's application, DI and startup providers.
@RequiresApi(28)
class DebugFactory : android.app.AppComponentFactory() {
    override fun instantiateApplication(cl: ClassLoader, className: String): Application =
        if (Application.getProcessName().endsWith(":diagnostics")) Application()
        else super.instantiateApplication(cl, className)
}

// Android creates providers before Application.onCreate, even on a cold launch.
class DebugStartup : ContentProvider() {
    override fun onCreate(): Boolean {
        val file = File(checkNotNull(context).noBackupFilesDir, "last-debug-crash.txt")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                file.writeText(DebugLauncherActivity.formatCrash(error))
            } finally {
                previous?.uncaughtException(thread, error)
            }
        }
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun getType(uri: Uri): String? = null
}
