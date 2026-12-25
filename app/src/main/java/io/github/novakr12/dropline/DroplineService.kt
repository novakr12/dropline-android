package io.github.novakr12.dropline

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class DroplineService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var probeJob: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as DroplineApp
        app.engine.start()
        app.nsd.start()

        val openPi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val sendPi = PendingIntent.getActivity(
            this,
            1,
            SendClipboardActivity.intent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = NotificationCompat.Builder(this, DroplineApp.CHANNEL_BG)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Dropline")
            .setContentText("Ready on port ${app.engine.listeningPort}")
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(R.drawable.ic_tile_clipboard, getString(R.string.action_send_clipboard), sendPi)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: IllegalStateException) {
            stopSelf()
            return START_NOT_STICKY
        }
        app.onReceiverServiceRunning()

        if (probeJob?.isActive != true) {
            probeJob = scope.launch {
                while (isActive) {
                    app.engine.probeTrustedPeers()
                    delay(60_000L)
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        probeJob?.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val NOTIF_ID = 1
    }
}
