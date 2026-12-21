package io.github.novakr12.dropline.ui

import android.content.ClipData
import android.content.ClipDescription
import android.os.Build

/** Returns true when a clipboard item is marked sensitive (e.g. from a password manager). */
fun isSensitiveClip(clip: ClipData?): Boolean {
    val extras = clip?.description?.extras ?: return false
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        if (extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)) return true
    }
    return extras.getBoolean("android.content.extra.IS_SENSITIVE", false)
}
