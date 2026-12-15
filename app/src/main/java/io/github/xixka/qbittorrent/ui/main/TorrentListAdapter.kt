package io.github.xixka.qbittorrent.ui.main

import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import io.github.xixka.qbittorrent.R
import io.github.xixka.qbittorrent.databinding.ItemTorrentListBinding
import io.github.xixka.qbittorrent.model.TorrentInfo
import io.github.xixka.qbittorrent.util.Format
import io.github.xixka.qbittorrent.util.TorrentStateColors
import io.github.xixka.qbittorrent.util.TorrentStates

/**
 * LibreTorrent-style torrent list card: tonal pause/play button, name,
 * linear progress, status + speed line, counters + peers, error chip.
 */
class TorrentListAdapter(
    private val onClick: (TorrentInfo) -> Unit,
    private val onTogglePause: (TorrentInfo, Boolean) -> Unit,
    private val onLongClick: (TorrentInfo) -> Unit,
) : ListAdapter<TorrentInfo, TorrentListAdapter.ViewHolder>(DIFF) {

    private val selected = HashSet<String>()

    fun isSelected(hash: String) = hash in selected
    fun selectedHashes() = selected.toList()
    fun selectedCount() = selected.size

    /** Flips one hash in the selection. With a valid [position] only that
     *  row rebinds, keeping the DiffUtil animations of the live list. */
    fun toggleSelection(hash: String, position: Int = RecyclerView.NO_POSITION): Int {
        if (!selected.add(hash)) selected.remove(hash)
        if (position in 0 until itemCount) notifyItemChanged(position) else notifyDataSetChanged()
        return selected.size
    }

    fun clearSelection() {
        selected.clear()
        notifyDataSetChanged()
    }

    fun selectAll(all: List<TorrentInfo>) {
        selected.clear()
        all.forEach { selected.add(it.hash) }
        notifyDataSetChanged()
    }

    /** qBC parity: the new selection becomes everything that was NOT
     *  selected (within the currently listed torrents). */
    fun invertSelection(all: List<TorrentInfo>) {
        val inverted = all.map { it.hash }.filter { it !in selected }
        selected.clear()
        selected.addAll(inverted)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
        ViewHolder(ItemTorrentListBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(private val binding: ItemTorrentListBinding) :
        RecyclerView.ViewHolder(binding.root) {

        init {
            ViewCompat.setAccessibilityDelegate(
                binding.pauseButton,
                object : AccessibilityDelegateCompat() {
                    override fun onInitializeAccessibilityNodeInfo(
                        host: View,
                        info: AccessibilityNodeInfoCompat,
                    ) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.isCheckable = false
                    }
                },
            )
        }

        fun bind(t: TorrentInfo) {
            binding.name.text = t.name
            // Same state-color mapping as the detail overview bar
            // (qBC TorrentStateColor parity) so the two agree everywhere.
            val (indicator, track) = TorrentStateColors.resolve(binding.root, t.state)
            binding.progress.apply {
                setIndicatorColor(indicator)
                trackColor = track
                progress = (t.progress * 100).toInt()
            }
            binding.status.text = binding.root.context.getString(TorrentStates.labelRes(t.state))

            binding.downloadUploadSpeed.text = buildString {
                append("↓ ${Format.speed(t.dlSpeed)} | ↑ ${Format.speed(t.upSpeed)}")
            }
            binding.downloadCounter.text = buildString {
                // LibreTorrent download_counter_ETA_template parity:
                // "received/total • percent% • ETA" — the ETA shows ∞ at the
                // engine's 8640000 s cap, is omitted at 0 (finished/seeding),
                // and 100%-complete torrents report the total as received.
                val total = Format.size(t.size)
                val received = if (t.progress >= 1.0) total else Format.size(t.completed)
                val percent = if (t.size == 0L) 0 else (t.progress * 100).toInt().coerceIn(0, 100)
                append(received).append("/").append(total)
                append(" • ").append(percent).append("%")
                when {
                    t.eta >= 8640000L -> append(" • ∞")
                    t.eta > 0L -> append(" • ").append(DateUtils.formatElapsedTime(t.eta))
                }
            }
            binding.peers.text = "${t.numSeeds}/${t.numLeechsTotal}"

            // TorrentInfo.isPaused matches the API state case-insensitively
            // ("pausedDL" / "stoppedUP" / …). A previous case-sensitive
            // startsWith("pauseddl") here never matched the real API values,
            // so the button always believed the torrent was running: tapping
            // it on a paused torrent re-sent pause and it could never resume.
            (binding.pauseButton as MaterialButton).isChecked = !t.isPaused
            binding.pauseButton.contentDescription = binding.root.context.getString(
                if (t.isPaused) R.string.resume_torrent else R.string.pause_torrent,
            )
            binding.pauseButton.setOnClickListener {
                onTogglePause(t, t.isPaused)
            }

            val error = t.state.startsWith("error") || t.state.startsWith("missing")
            binding.errorContainer.visibility = if (error) android.view.View.VISIBLE else android.view.View.GONE
            if (error) {
                binding.error.text = if (t.state.startsWith("missing")) {
                    binding.root.context.getString(R.string.state_missing_files)
                } else {
                    binding.root.context.getString(R.string.state_error)
                }
            }

            binding.card.isChecked = t.hash in selected
            binding.card.setOnClickListener {
                if (selected.isNotEmpty()) {
                    toggleSelection(t.hash, bindingAdapterPosition)
                    onLongClick(t)
                    binding.card.isChecked = t.hash in selected
                } else {
                    onClick(t)
                }
            }
            binding.card.setOnLongClickListener {
                toggleSelection(t.hash, bindingAdapterPosition)
                onLongClick(t)
                binding.card.isChecked = t.hash in selected
                true
            }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<TorrentInfo>() {
            override fun areItemsTheSame(oldItem: TorrentInfo, newItem: TorrentInfo) =
                oldItem.hash == newItem.hash

            override fun areContentsTheSame(oldItem: TorrentInfo, newItem: TorrentInfo) =
                oldItem == newItem
        }
    }
}
