package io.github.novakr12.dropline.ui

import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import io.github.novakr12.dropline.R
import io.github.novakr12.dropline.core.ActivityItem
import io.github.novakr12.dropline.core.ActivityKind
import io.github.novakr12.dropline.core.DiscoveredPeer
import io.github.novakr12.dropline.core.LinkKind
import io.github.novakr12.dropline.core.shortFingerprint

data class PeerRow(val peer: DiscoveredPeer, val selected: Boolean)

class PeerAdapter(
    private val onSelect: (DiscoveredPeer) -> Unit,
    private val onClip: (DiscoveredPeer) -> Unit,
    private val onPair: (DiscoveredPeer) -> Unit,
    private val onUnpair: (DiscoveredPeer) -> Unit,
) : ListAdapter<PeerRow, PeerAdapter.Holder>(PeerDiff) {

    fun submit(list: List<DiscoveredPeer>, selected: String?) {
        submitList(list.map { PeerRow(it, selected?.equals(it.fingerprint, ignoreCase = true) == true) })
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_peer, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val row = getItem(position)
        val peer = row.peer
        val ctx = holder.itemView.context

        holder.card.setBackgroundResource(if (row.selected) R.drawable.bg_card_selected else R.drawable.bg_card)
        holder.name.text = peer.name
        holder.os.text = peer.os.label

        val link = peer.primaryLink()
        holder.link.text = when {
            !peer.online -> "Offline"
            link == LinkKind.TAILSCALE -> "Tailscale"
            link == LinkKind.LAN -> "LAN"
            else -> "Online"
        }
        if (peer.online) {
            holder.link.setBackgroundResource(R.drawable.bg_chip_success)
            holder.link.setTextColor(ContextCompat.getColor(ctx, R.color.dl_success))
        } else {
            holder.link.setBackgroundResource(R.drawable.bg_chip)
            holder.link.setTextColor(ContextCompat.getColor(ctx, R.color.dl_muted))
        }

        val hostPart = peer.primaryHost()?.let { " · $it" }.orEmpty()
        holder.sub.text = shortFingerprint(peer.fingerprint) + hostPart

        holder.card.setOnClickListener { onSelect(peer) }
        if (peer.paired) {
            holder.action1.text = "Clip"
            holder.action1.setOnClickListener { onClip(peer) }
            holder.action2.visibility = View.VISIBLE
            holder.action2.text = "Unpair"
            holder.action2.setOnClickListener { onUnpair(peer) }
        } else {
            holder.action1.text = "Pair"
            holder.action1.setOnClickListener { onPair(peer) }
            holder.action2.visibility = View.GONE
        }
    }

    class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val card: View = v.findViewById(R.id.peerCard)
        val name: TextView = v.findViewById(R.id.peerName)
        val os: TextView = v.findViewById(R.id.peerOs)
        val link: TextView = v.findViewById(R.id.peerLink)
        val sub: TextView = v.findViewById(R.id.peerSub)
        val action1: TextView = v.findViewById(R.id.peerAction1)
        val action2: TextView = v.findViewById(R.id.peerAction2)
    }

    private object PeerDiff : DiffUtil.ItemCallback<PeerRow>() {
        override fun areItemsTheSame(oldItem: PeerRow, newItem: PeerRow): Boolean =
            oldItem.peer.fingerprint.equals(newItem.peer.fingerprint, ignoreCase = true)

        override fun areContentsTheSame(oldItem: PeerRow, newItem: PeerRow): Boolean =
            oldItem == newItem
    }
}

class ActivityAdapter(
    private val onCopy: (String) -> Unit,
    private val onOpen: (String) -> Unit,
    private val onOpenFolder: (String) -> Unit,
) : ListAdapter<ActivityItem, ActivityAdapter.Holder>(ActivityDiff) {

    private val expandedIds = mutableSetOf<Long>()

    fun submit(list: List<ActivityItem>) {
        submitList(list)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_activity, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = getItem(position)
        holder.kind.text = item.kind.label
        holder.peer.text = item.peerName
        holder.detail.text = item.detail

        val expandable = item.fullText != null && item.fullText != item.summary
        val expanded = expandable && item.id in expandedIds
        holder.summary.text = if (expanded) item.fullText else item.summary
        holder.summary.maxLines = if (expanded) Int.MAX_VALUE else 2
        holder.summary.ellipsize = if (expanded) null else TextUtils.TruncateAt.END
        if (expandable) {
            holder.summary.setOnClickListener {
                if (!expandedIds.add(item.id)) expandedIds.remove(item.id)
                val at = holder.bindingAdapterPosition
                if (at != RecyclerView.NO_POSITION) notifyItemChanged(at)
            }
        } else {
            holder.summary.setOnClickListener(null)
        }

        val copyText = item.fullText ?: item.summary.takeIf {
            item.kind in setOf(
                ActivityKind.NOTE_RECEIVED,
                ActivityKind.NOTE_SENT,
                ActivityKind.URL_RECEIVED,
                ActivityKind.URL_SENT,
            )
        }
        holder.copy.visibility = if (copyText != null) View.VISIBLE else View.GONE
        holder.copy.setOnClickListener { copyText?.let(onCopy) }

        val received = item.kind == ActivityKind.FILE_RECEIVED && item.locations.isNotEmpty()
        holder.openRow.visibility = if (received) View.VISIBLE else View.GONE
        holder.open.visibility = if (item.locations.size == 1) View.VISIBLE else View.GONE
        holder.open.setOnClickListener { item.locations.firstOrNull()?.let(onOpen) }
        holder.folder.setOnClickListener { item.locations.firstOrNull()?.let(onOpenFolder) }
    }

    class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val kind: TextView = v.findViewById(R.id.actKind)
        val peer: TextView = v.findViewById(R.id.actPeer)
        val detail: TextView = v.findViewById(R.id.actDetail)
        val summary: TextView = v.findViewById(R.id.actSummary)
        val copy: TextView = v.findViewById(R.id.actCopy)
        val openRow: View = v.findViewById(R.id.actOpenRow)
        val open: TextView = v.findViewById(R.id.actOpen)
        val folder: TextView = v.findViewById(R.id.actFolder)
    }

    private object ActivityDiff : DiffUtil.ItemCallback<ActivityItem>() {
        override fun areItemsTheSame(oldItem: ActivityItem, newItem: ActivityItem): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: ActivityItem, newItem: ActivityItem): Boolean =
            oldItem == newItem
    }
}
