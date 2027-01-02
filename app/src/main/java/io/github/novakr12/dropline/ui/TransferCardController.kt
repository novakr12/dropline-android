package io.github.novakr12.dropline.ui

import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import io.github.novakr12.dropline.R
import io.github.novakr12.dropline.core.TransferDirection
import io.github.novakr12.dropline.core.TransferProgress
import io.github.novakr12.dropline.core.formatBytes

/**
 * Owns the transfer card: binds its views from [root], keeps the speed/ETA bookkeeping
 * and renders [TransferProgress] into the card and its single-file progress row.
 */
class TransferCardController(
    root: View,
    private val onCancel: (String) -> Unit,
    private val onDismiss: () -> Unit,
    private val onOpenFile: (String) -> Unit,
    private val onOpenFolder: (String) -> Unit,
) {
    private val transferCard: View = root.findViewById(R.id.transferCard)
    private val transferTitle: TextView = root.findViewById(R.id.transferTitle)
    private val transferBytes: TextView = root.findViewById(R.id.transferBytes)
    private val transferBar: ProgressBar = root.findViewById(R.id.transferBar)
    private val transferFile: View = root.findViewById(R.id.transferFile)
    private val transferActions: View = root.findViewById(R.id.transferActions)
    private val btnOpenReceived: TextView = root.findViewById(R.id.btnOpenReceived)
    private val btnOpenReceivedFolder: TextView = root.findViewById(R.id.btnOpenReceivedFolder)
    private val btnCancelTransfer: View = root.findViewById(R.id.btnCancelTransfer)
    private val btnDismissTransfer: View = root.findViewById(R.id.btnDismissTransfer)

    private var transferStartId: String? = null
    private var transferStartMs: Long = 0L

    init {
        btnDismissTransfer.setOnClickListener { onDismiss() }
    }

    fun showTransfer(prog: TransferProgress?) {
        if (prog == null) {
            transferCard.visibility = View.GONE
            return
        }
        transferCard.visibility = View.VISIBLE
        val dir = if (prog.direction == TransferDirection.SEND) "Sending" else "Receiving"
        val several = prog.filesTotal > 1
        transferTitle.text = when {
            prog.error != null -> "Failed: ${prog.error}"
            prog.finished -> "$dir complete · ${prog.peerName}"
            prog.currentFile == "Preparing…" -> "Preparing…"
            several && prog.direction == TransferDirection.SEND -> "Sending ${prog.filesTotal} files to ${prog.peerName}"
            several -> "Receiving ${prog.filesTotal} files from ${prog.peerName}"
            else -> "$dir ${prog.fileLabel}"
        }
        if (!prog.finished && prog.bytesDone > 0L) {
            if (transferStartId != prog.transferId) {
                transferStartId = prog.transferId
                transferStartMs = System.currentTimeMillis()
            }
        } else if (prog.finished || transferStartId != prog.transferId) {
            transferStartId = null
            transferStartMs = 0L
        }
        val baseBytes = if (several) {
            "${(prog.fraction * 100).toInt()}%"
        } else {
            "${formatBytes(prog.bytesDone)} / ${formatBytes(prog.bytesTotal)}"
        }
        val speedEta = if (!prog.finished && transferStartId == prog.transferId && prog.bytesDone > 0L) {
            formatSpeedEta(prog.bytesDone, prog.bytesTotal, System.currentTimeMillis() - transferStartMs)
        } else {
            null
        }
        transferBytes.text = if (speedEta != null) "$speedEta · $baseBytes" else baseBytes
        transferBar.progress = (prog.fraction * 1000).toInt()
        val file = prog.takeIf { several && !it.finished && it.fileBytesTotal > 0L }
        showFileProgress(transferFile, file?.fileLabel, file)
        btnCancelTransfer.visibility = if (!prog.finished) View.VISIBLE else View.GONE
        btnCancelTransfer.setOnClickListener { onCancel(prog.transferId) }
        btnDismissTransfer.visibility = if (prog.finished) View.VISIBLE else View.GONE
        transferActions.visibility = if (!prog.finished || prog.saved.isNotEmpty()) View.VISIBLE else View.GONE
        btnOpenReceived.visibility = if (prog.saved.size == 1) View.VISIBLE else View.GONE
        btnOpenReceivedFolder.visibility = if (prog.saved.isNotEmpty()) View.VISIBLE else View.GONE
        btnOpenReceived.setOnClickListener { prog.saved.firstOrNull()?.let(onOpenFile) }
        btnOpenReceivedFolder.setOnClickListener { prog.saved.firstOrNull()?.let(onOpenFolder) }
    }

    /** Renders a per-file progress row ([group]) inside the transfer card or the backup card. */
    internal fun showFileProgress(group: View, label: String?, progress: TransferProgress?) {
        if (label == null) {
            group.visibility = View.GONE
            return
        }
        group.visibility = View.VISIBLE
        val labelView = group.findViewById<TextView>(R.id.fileLabel)
        val bytesView = group.findViewById<TextView>(R.id.fileBytes)
        val bar = group.findViewById<ProgressBar>(R.id.fileBar)
        labelView.text = label
        val total = progress?.fileBytesTotal ?: 0L
        bytesView.text = if (progress != null && total > 0L) {
            "${formatBytes(progress.fileBytesDone)} / ${formatBytes(total)}"
        } else {
            ""
        }
        bar.progress = ((progress?.fileFraction ?: 0.0) * 1000).toInt()
    }

    companion object {
        /**
         * Renders the "speed · ETA" line for an in-flight transfer, or `null` while there is not
         * enough data to estimate anything (first 350 ms, no bytes yet, or a sub-1 B/s rate).
         */
        internal fun formatSpeedEta(bytesDone: Long, bytesTotal: Long, elapsedMs: Long): String? {
            if (elapsedMs < 350L || bytesDone <= 0L) return null
            val rate = bytesDone.toDouble() / (elapsedMs.toDouble() / 1000.0)
            if (rate < 1.0) return null
            val speed = "${formatBytes(rate.toLong())}/s"
            if (bytesTotal > bytesDone) {
                val etaSecs = kotlin.math.ceil((bytesTotal - bytesDone).toDouble() / rate).toLong().coerceAtLeast(1L)
                val eta = when {
                    etaSecs >= 3600L -> "${etaSecs / 3600L}h ${(etaSecs % 3600L) / 60L}m"
                    etaSecs >= 60L -> "${etaSecs / 60L}m ${etaSecs % 60L}s"
                    else -> "${etaSecs}s"
                }
                return "$speed · $eta left"
            }
            return speed
        }
    }
}
