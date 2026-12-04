package com.example.aimpwrapped.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.aimpwrapped.data.TrackEntity
import com.example.aimpwrapped.databinding.ItemTrackBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class TrackAdapter(
    private val onTrackClick: ((TrackEntity) -> Unit)? = null,
    private val onTrackLongClick: ((TrackEntity) -> Unit)? = null
) : ListAdapter<TrackEntity, TrackAdapter.TrackViewHolder>(DiffCallback) {

    var sortByDuration: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TrackViewHolder {
        val binding = ItemTrackBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return TrackViewHolder(binding, onTrackClick, onTrackLongClick)
    }

    override fun onBindViewHolder(holder: TrackViewHolder, position: Int) {
        holder.bind(getItem(position), position + 1, sortByDuration)
        holder.itemView.alpha = 0f
        holder.itemView.translationY = 24f
        holder.itemView.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(260L)
            .setStartDelay((position.coerceAtMost(8) * 25L))
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    class TrackViewHolder(
        private val binding: ItemTrackBinding,
        private val onTrackClick: ((TrackEntity) -> Unit)?,
        private val onTrackLongClick: ((TrackEntity) -> Unit)?
    ) : RecyclerView.ViewHolder(binding.root) {

        private val dateFormatter = SimpleDateFormat("d MMM yyyy HH:mm", Locale.FRENCH)

        fun bind(item: TrackEntity, rank: Int, sortByDuration: Boolean) {
            binding.tvRank.text = "#$rank"
            binding.tvTrackTitle.text = item.title
            binding.tvTrackArtist.text = item.artist
            AlbumArtStorage.bindTrackArt(binding.ivTrackArt, item.title, item.artist)

            binding.root.setOnClickListener {
                it.animate().scaleX(0.97f).scaleY(0.97f).setDuration(80L).withEndAction {
                    it.animate().scaleX(1f).scaleY(1f).setDuration(100L).start()
                }.start()
                onTrackClick?.invoke(item)
            }

            binding.root.setOnLongClickListener {
                onTrackLongClick?.invoke(item)
                true
            }

            val formattedDate = dateFormatter.format(Date(item.lastPlayedAt))
            val durationStr = WrappedPeriodCalculator.formatDuration(item.totalDurationMs)
            val playsStr = if (item.playCount <= 1) "${item.playCount} écoute" else "${item.playCount} écoutes"

            if (sortByDuration) {
                binding.tvPlayCount.text = durationStr
                binding.tvLastPlayed.text = "$playsStr • Dernière : $formattedDate"
            } else {
                binding.tvPlayCount.text = playsStr
                binding.tvLastPlayed.text = "$durationStr • Dernière : $formattedDate"
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<TrackEntity>() {
        override fun areItemsTheSame(oldItem: TrackEntity, newItem: TrackEntity): Boolean {
            return oldItem.title == newItem.title && oldItem.artist == newItem.artist
        }

        override fun areContentsTheSame(oldItem: TrackEntity, newItem: TrackEntity): Boolean {
            return oldItem == newItem
        }
    }
}