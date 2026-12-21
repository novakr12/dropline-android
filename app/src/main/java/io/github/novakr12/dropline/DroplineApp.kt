package io.github.novakr12.dropline

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.novakr12.dropline.core.DroplineCallbacks
import io.github.novakr12.dropline.core.DroplineEngine
import io.github.novakr12.dropline.core.NsdDiscovery
import io.github.novakr12.dropline.core.ReceivedFileHandle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger

class DroplineApp : Application(), DroplineCallbacks {
    lateinit var engine: DroplineEngine
        private set
    lateinit var nsd: NsdDiscovery
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val notifIds = AtomicInteger(100)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        val defaultName = Build.MODEL.ifBlank { "Android" }
        engine = DroplineEngine(
            storageDir = filesDir,
            defaultDeviceName = defaultName,
            callbacks = this,
        )
        nsd = NsdDiscovery(this, engine)
        appScope.launch {
            engine.start()
            nsd.start()
        }
    }

    fun startReceiverService() {
        val intent = Intent(this, DroplineService::class.java)
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (_: Exception) {
        }
    }

    fun stopReceiverService() {
        stopService(Intent(this, DroplineService::class.java))
    }

    private fun createNotificationChannels() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val bg = NotificationChannel(
            CHANNEL_BG,
            getString(R.string.notif_channel_bg),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { setShowBadge(false) }
        val events = NotificationChannel(
            CHANNEL_EVENTS,
            getString(R.string.notif_channel_events),
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        mgr.createNotificationChannel(bg)
        mgr.createNotificationChannel(events)
    }

    override fun createReceivedFile(transferId: String, index: Int, relPath: String): ReceivedFileHandle {
        val baseName = File(relPath).name.ifBlank { "file-$index" }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, baseName)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Dropline")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Failed to create download entry for $baseName")
            val out = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("Failed to open output stream for $baseName")
            return object : ReceivedFileHandle {
                override val output: OutputStream = out
                override val location: String = uri.toString()
                override fun commit() {
                    val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                    resolver.update(uri, done, null, null)
                }

                override fun abort() {
                    try {
                        resolver.delete(uri, null, null)
                    } catch (_: Exception) {
                    }
                }
            }
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "Dropline",
            )
            dir.mkdirs()
            val part = File(dir, ".$transferId-$index.part")
            val target = uniqueFile(dir, baseName)
            return object : ReceivedFileHandle {
                override val output: OutputStream = FileOutputStream(part)
                override val location: String = target.absolutePath
                override fun commit() {
                    if (!part.renameTo(target)) {
                        part.copyTo(target, overwrite = true)
                        part.delete()
                    }
                }

                override fun abort() {
                    part.delete()
                }
            }
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        val candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        for (i in 2..9999) {
            val next = File(dir, "$stem ($i)$ext")
            if (!next.exists()) return next
        }
        return File(dir, "$stem-${System.currentTimeMillis()}$ext")
    }

    override fun onClipboardText(peerName: String, text: String) {
        mainHandler.post {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Dropline", text))
            } catch (_: Exception) {
            }
            val preview = text.lineSequence().firstOrNull()?.take(80).orEmpty()
            postNotification("Clipboard from $peerName", preview, copyText = text)
        }
    }

    override fun onOpenUrl(peerName: String, url: String) {
        val id = notifIds.getAndIncrement()
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pi = PendingIntent.getActivity(
            this,
            id,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        postNotification("Link from $peerName", url, pendingIntent = pi, copyText = url, forcedId = id)
    }

    override fun onNote(peerName: String, text: String) {
        postNotification("Note from $peerName", text, copyText = text)
    }

    override fun onFileReceived(peerName: String, summary: String, location: String?) {
        val id = notifIds.getAndIncrement()
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pi = PendingIntent.getActivity(
            this,
            id,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        postNotification("From $peerName", summary, pendingIntent = pi, forcedId = id)
    }

    override fun onPaired(peerName: String) {
        postNotification("Dropline", "Paired with $peerName")
    }

    fun pushClipboardToBestPeer(text: String) {
        val peers = engine.peers.value
        val peer = peers.firstOrNull { it.paired && it.online } ?: peers.firstOrNull { it.paired }
        if (peer == null) {
            mainHandler.post {
                Toast.makeText(this, "No paired Dropline device", Toast.LENGTH_SHORT).show()
            }
            return
        }
        appScope.launch {
            runCatching { engine.sendClipboardText(peer.fingerprint, text) }
                .onSuccess { link ->
                    mainHandler.post {
                        Toast.makeText(
                            this@DroplineApp,
                            "Sent clipboard to ${peer.name} (${link.label})",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
                .onFailure { err ->
                    mainHandler.post {
                        Toast.makeText(
                            this@DroplineApp,
                            err.message ?: "Failed to send clipboard",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
        }
    }

    private fun postNotification(
        title: String,
        body: String,
        pendingIntent: PendingIntent? = null,
        copyText: String? = null,
        forcedId: Int? = null,
    ) {
        val id = forcedId ?: notifIds.getAndIncrement()
        val builder = NotificationCompat.Builder(this, CHANNEL_EVENTS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
        if (pendingIntent != null) builder.setContentIntent(pendingIntent)
        if (!copyText.isNullOrEmpty()) {
            val copyIntent = Intent(this, CopyActionReceiver::class.java)
                .putExtra(CopyActionReceiver.EXTRA_TEXT, copyText)
            val copyPi = PendingIntent.getBroadcast(
                this,
                id + 10_000,
                copyIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(0, "Copy", copyPi)
        }
        try {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.notify(id, builder.build())
        } catch (_: SecurityException) {
        }
    }

    companion object {
        const val CHANNEL_BG = "dropline_bg"
        const val CHANNEL_EVENTS = "dropline_events"
    }
}
