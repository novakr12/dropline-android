package io.github.novakr12.dropline

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import io.github.novakr12.dropline.core.BackupItem
import io.github.novakr12.dropline.core.CAMERA_FOLDER
import io.github.novakr12.dropline.core.isWindowsReservedName
import io.github.novakr12.dropline.core.photoFolder
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal val UNSAFE_NAME_CHARS = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")

val photoPermissions: Array<String> = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.ACCESS_MEDIA_LOCATION,
    )
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> arrayOf(
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.ACCESS_MEDIA_LOCATION,
    )
    else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
}

fun Context.canReadAllPhotos(): Boolean = photoPermissions.all {
    ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
}

fun Context.findPhotos(deviceName: String, folders: Set<String>): List<BackupItem> {
    val month = SimpleDateFormat("yyyy-MM", Locale.ROOT)
    val device = "Photos/${safeName(deviceName)}"
    return mediaRows(
        arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.Images.ImageColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATA,
        )
    ) { collection, it ->
        val data = it.getString(5) ?: return@mediaRows null
        val folder = photoFolder(data)
        if (folder !in folders) return@mediaRows null
        val uri = ContentUris.withAppendedId(collection, it.getLong(0))
        val name = safeName(it.getString(1) ?: "${it.getLong(0)}")
        val modified = it.getLong(3)
        val taken = it.getLong(4).takeIf { ms -> ms > 0 } ?: (modified * 1000)
        val dir = if (folder == CAMERA_FOLDER) device else "$device/${safeName(folder.substringAfterLast('/'))}"
        val size = if (it.isNull(2)) null else it.getLong(2).takeIf { bytes -> bytes > 0L }
        BackupItem(
            key = "$name|${size ?: 0L}|$modified",
            relPath = "$dir/${month.format(Date(taken))}/$name",
            size = size,
            open = { openOriginal(uri) },
        )
    }
}

fun Context.countPhotoFolders(): Map<String, Int> =
    mediaRows(arrayOf(MediaStore.MediaColumns.DATA)) { _, row -> row.getString(0)?.let(::photoFolder) }
        .groupingBy { it }
        .eachCount()

private fun <T> Context.mediaRows(
    columns: Array<String>,
    row: (collection: Uri, cursor: Cursor) -> T?,
): List<T> {
    val collections = listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
    return collections.flatMap { collection ->
        val cursor = contentResolver.query(
            collection,
            columns,
            null,
            null,
            MediaStore.MediaColumns.DATE_MODIFIED,
        ) ?: error("Android did not return your photos")
        cursor.use {
            buildList {
                while (it.moveToNext()) row(collection, it)?.let(::add)
            }
        }
    }
}

private fun Context.openOriginal(uri: Uri) = contentResolver.openInputStream(
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.setRequireOriginal(uri) else uri
) ?: throw IOException("Cannot read $uri")

internal fun safeName(name: String): String {
    val safe = name.replace(UNSAFE_NAME_CHARS, "_").trim(' ', '.').ifEmpty { "Android" }
    return if (isWindowsReservedName(safe)) "_$safe" else safe
}
