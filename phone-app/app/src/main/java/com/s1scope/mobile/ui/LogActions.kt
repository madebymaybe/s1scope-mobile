package com.s1scope.mobile.ui

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import com.s1scope.mobile.log.AppLog

/**
 * Shares the current log files through the FileProvider declared in the
 * manifest. Nothing outside `filesDir/logs` can be requested through it.
 */
fun shareLogs(context: Context) {
    val files = AppLog.logFiles()
    if (files.isEmpty()) {
        Toast.makeText(context, "No log files yet", Toast.LENGTH_SHORT).show()
        return
    }
    val authority = "${context.packageName}.fileprovider"
    val uris = files.mapNotNull { file ->
        runCatching { FileProvider.getUriForFile(context, authority, file) }.getOrNull()
    }
    if (uris.isEmpty()) {
        Toast.makeText(context, "Could not read log files", Toast.LENGTH_SHORT).show()
        return
    }

    val send = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).apply { putExtra(Intent.EXTRA_STREAM, uris.first()) }
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }
    }.apply {
        type = "text/plain"
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        putExtra(Intent.EXTRA_SUBJECT, "S1Scope Mobile logs")
    }
    context.startActivity(Intent.createChooser(send, "Export logs"))
}

/** Deletes the log files; the next log line starts a fresh file. */
fun clearLogs(context: Context) {
    AppLog.clear()
    AppLog.i("App", "logs cleared by user")
    Toast.makeText(context, "Logs cleared", Toast.LENGTH_SHORT).show()
}
