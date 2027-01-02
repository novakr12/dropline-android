package io.github.novakr12.dropline.ui

import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import java.io.File

private const val APK_TYPE = "application/vnd.android.package-archive"
internal const val STORAGE_AUTHORITY = "com.android.externalstorage.documents"
internal const val DOWNLOADS_AUTHORITY = "com.android.providers.downloads.documents"

fun Context.openReceivedFile(location: String): String? {
    val uri = if (location.startsWith("content:")) {
        Uri.parse(location)
    } else {
        FileProvider.getUriForFile(this, "$packageName.files", File(location))
    }
    try {
        contentResolver.openFileDescriptor(uri, "r")?.close()
    } catch (_: Exception) {
        return "The file was moved or deleted"
    }
    val type = contentResolver.getType(uri) ?: "application/octet-stream"
    if (type == APK_TYPE) return openReceivedFolder(location)
    val view = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, type)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    return if (tryStart(view)) null else "No app can open this file"
}

/** Opens the folder [location] was saved in: the one picked with "Save to…", or Downloads/Dropline. */
fun Context.openReceivedFolder(location: String?): String? {
    val saved = location?.let(Uri::parse)
    val folder = if (saved != null && DocumentsContract.isTreeUri(saved)) {
        DocumentsContract.buildDocumentUri(saved.authority, DocumentsContract.getTreeDocumentId(saved))
    } else {
        DocumentsContract.buildDocumentUri(
            STORAGE_AUTHORITY,
            "primary:${Environment.DIRECTORY_DOWNLOADS}/Dropline",
        )
    }
    val show = Intent(Intent.ACTION_VIEW)
        .setDataAndType(folder, DocumentsContract.Document.MIME_TYPE_DIR)
    val opened = tryStart(show) || tryStart(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
    return if (opened) null else "No file manager found"
}

private fun Context.tryStart(intent: Intent): Boolean = try {
    startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}
