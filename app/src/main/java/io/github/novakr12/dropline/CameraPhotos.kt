package io.github.novakr12.dropline

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import io.github.novakr12.dropline.core.BackupItem
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val UNSAFE_NAME_CHARS = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")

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

fun Context.findCameraPhotos(deviceName: String): List<BackupItem> {
    val month = SimpleDateFormat("yyyy-MM", Locale.ROOT)
    val folder = "Photos/${safeName(deviceName)}"
    val collections = listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
    return collections.flatMap { collection ->
        val cursor = contentResolver.query(
            collection,
            arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.Images.ImageColumns.DATE_TAKEN,
            ),
            "${MediaStore.MediaColumns.DATA} LIKE ?",
            arrayOf("%/DCIM/Camera/%"),
            MediaStore.MediaColumns.DATE_MODIFIED,
        ) ?: error("Android did not return your photos")
        cursor.use {
            buildList {
                while (it.moveToNext()) {
                    val uri = ContentUris.withAppendedId(collection, it.getLong(0))
                    val name = safeName(it.getString(1) ?: "${it.getLong(0)}")
                    val modified = it.getLong(3)
                    val taken = it.getLong(4).takeIf { ms -> ms > 0 } ?: (modified * 1000)
                    add(
                        BackupItem(
                            key = "$name|${it.getLong(2)}|$modified",
                            relPath = "$folder/${month.format(Date(taken))}/$name",
                            open = { openOriginal(uri) },
                        )
                    )
                }
            }
        }
    }
}

private fun Context.openOriginal(uri: Uri) = contentResolver.openInputStream(
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.setRequireOriginal(uri) else uri
) ?: throw IOException("Cannot read $uri")

private fun safeName(name: String) = name.replace(UNSAFE_NAME_CHARS, "_").trim(' ', '.').ifEmpty { "Android" }
