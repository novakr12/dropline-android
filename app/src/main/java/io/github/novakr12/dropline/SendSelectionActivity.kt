package io.github.novakr12.dropline

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

class SendSelectionActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty()
        if (intent.action == Intent.ACTION_PROCESS_TEXT && text.isNotBlank()) {
            (application as DroplineApp).sendClipboardFrom(this, text)
        } else {
            finish()
        }
    }
}
