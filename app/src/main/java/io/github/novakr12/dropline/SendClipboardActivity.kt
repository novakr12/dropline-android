package io.github.novakr12.dropline

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import io.github.novakr12.dropline.ui.isSensitiveClip

/**
 * Transparent trampoline launched by the Quick Settings tile and the notification so clipboard reading runs
 * with window focus (required on Android 10+).
 */
class SendClipboardActivity : AppCompatActivity() {
    private var handled = false
    private val fallbackHandler = Handler(Looper.getMainLooper())
    private val fallbackFinish = Runnable {
        if (!isFinishing) finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fallbackHandler.postDelayed(fallbackFinish, 1500L)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        fallbackHandler.removeCallbacks(fallbackFinish)
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip
        if (isSensitiveClip(clip)) {
            Toast.makeText(this, "Skipped sensitive clipboard item", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val text = clip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(this)
            ?.toString()
            .orEmpty()
        if (text.isEmpty()) {
            Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            finish()
        } else {
            (application as DroplineApp).sendClipboardFrom(this, text)
        }
    }

    override fun onDestroy() {
        fallbackHandler.removeCallbacks(fallbackFinish)
        super.onDestroy()
    }

    companion object {
        fun intent(context: Context): Intent =
            Intent(context, SendClipboardActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
    }
}
