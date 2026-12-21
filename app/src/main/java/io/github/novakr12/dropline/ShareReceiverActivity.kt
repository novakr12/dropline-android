package io.github.novakr12.dropline

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.novakr12.dropline.core.DiscoveredPeer
import io.github.novakr12.dropline.core.OutgoingFile
import io.github.novakr12.dropline.core.validateOpenUrl
import io.github.novakr12.dropline.ui.resolveDisplayName
import kotlinx.coroutines.launch

class ShareReceiverActivity : AppCompatActivity() {
    private val engine get() = (application as DroplineApp).engine

    private var sharedUris: List<Uri> = emptyList()
    private var sharedText: String? = null
    private var sending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_share_receiver)

        findViewById<View>(R.id.btnShareClose).setOnClickListener { finish() }
        extractPayload(intent)

        val subtitle = findViewById<TextView>(R.id.shareSubtitle)
        subtitle.text = when {
            sharedUris.size == 1 -> resolveDisplayName(contentResolver, sharedUris[0])
            sharedUris.size > 1 -> "${sharedUris.size} files"
            !sharedText.isNullOrBlank() -> sharedText!!.lineSequence().firstOrNull()?.take(60).orEmpty()
            else -> {
                finish()
                return
            }
        }

        val paired = engine.peers.value.filter { it.paired }
        if (paired.isEmpty()) {
            subtitle.text = "No paired devices yet"
            return
        }

        val recycler = findViewById<RecyclerView>(R.id.sharePeersRecycler)
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = SharePeerAdapter(paired) { peer ->
            sendTo(peer)
        }

        val progress = findViewById<ProgressBar>(R.id.shareProgress)
        lifecycleScope.launch {
            engine.transfer.collect { prog ->
                if (!sending || prog == null) return@collect
                if (prog.bytesTotal > 0L) {
                    progress.isIndeterminate = false
                    progress.progress = ((prog.bytesDone.toDouble() / prog.bytesTotal) * 1000.0)
                        .toInt()
                        .coerceIn(0, 1000)
                }
            }
        }

        lifecycleScope.launch {
            engine.probeTrustedPeers()
            val refreshed = engine.peers.value.filter { it.paired }
            if (refreshed.isNotEmpty() && !sending) {
                recycler.adapter = SharePeerAdapter(refreshed) { peer -> sendTo(peer) }
            }
        }
    }

    private fun sendTo(peer: DiscoveredPeer) {
        if (sending) return
        sending = true
        val title = findViewById<TextView>(R.id.shareTitle)
        val subtitle = findViewById<TextView>(R.id.shareSubtitle)
        val progress = findViewById<ProgressBar>(R.id.shareProgress)
        val recycler = findViewById<View>(R.id.sharePeersRecycler)
        recycler.visibility = View.GONE
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = true
        title.text = "Sending to ${peer.name}…"

        lifecycleScope.launch {
            val result = runCatching {
                when {
                    sharedUris.isNotEmpty() -> {
                        val files = sharedUris.map { uri ->
                            OutgoingFile(
                                name = resolveDisplayName(contentResolver, uri),
                                openInput = {
                                    contentResolver.openInputStream(uri)
                                        ?: throw IllegalStateException("Cannot read shared file")
                                },
                            )
                        }
                        engine.sendFiles(peer.fingerprint, files)
                        "Sent"
                    }
                    else -> {
                        val txt = sharedText.orEmpty().trim()
                        val validUrl = validateOpenUrl(txt)
                        if (validUrl != null) {
                            engine.sendUrl(peer.fingerprint, validUrl)
                            "Link opened"
                        } else {
                            engine.sendNote(peer.fingerprint, txt)
                            "Note sent"
                        }
                    }
                }
            }
            progress.visibility = View.GONE
            result.onSuccess {
                title.text = it
                subtitle.text = peer.name
                title.postDelayed({ finish() }, 900L)
            }.onFailure { err ->
                sending = false
                title.text = "Failed"
                subtitle.text = err.message ?: "Transfer error"
                recycler.visibility = View.VISIBLE
                findViewById<TextView>(R.id.btnShareClose).text = "Close"
            }
        }
    }

    private fun extractPayload(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = getParcelableUri(intent, Intent.EXTRA_STREAM)
                if (uri != null) {
                    sharedUris = listOf(uri)
                } else {
                    sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                sharedUris = getParcelableUriList(intent, Intent.EXTRA_STREAM)
            }
        }
    }

    private fun getParcelableUri(intent: Intent, key: String): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(key, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(key)
        }
    }

    private fun getParcelableUriList(intent: Intent, key: String): List<Uri> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(key, Uri::class.java).orEmpty()
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra<Uri>(key).orEmpty()
        }
    }

    private class SharePeerAdapter(
        private val items: List<DiscoveredPeer>,
        private val onClick: (DiscoveredPeer) -> Unit,
    ) : RecyclerView.Adapter<SharePeerAdapter.Holder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_share_peer, parent, false)
            return Holder(v)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val p = items[position]
            holder.name.text = p.name
            holder.meta.text = p.primaryLink()?.label ?: p.os.label
            holder.itemView.setOnClickListener { onClick(p) }
        }

        override fun getItemCount(): Int = items.size

        class Holder(v: View) : RecyclerView.ViewHolder(v) {
            val name: TextView = v.findViewById(R.id.sharePeerName)
            val meta: TextView = v.findViewById(R.id.sharePeerMeta)
        }
    }
}
