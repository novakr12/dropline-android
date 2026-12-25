package io.github.novakr12.dropline

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import io.github.novakr12.dropline.ui.openReceivedFile
import io.github.novakr12.dropline.ui.openReceivedFolder

class OpenReceivedActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val location = intent?.getStringExtra(EXTRA_LOCATION)
        val error = if (!location.isNullOrEmpty()) openReceivedFile(location) else openReceivedFolder()
        if (error != null) Toast.makeText(this, error, Toast.LENGTH_SHORT).show()
        finish()
    }

    companion object {
        const val EXTRA_LOCATION = "location"
    }
}
