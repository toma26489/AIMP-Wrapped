package com.example.aimpwrapped.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.aimpwrapped.R
import com.example.aimpwrapped.data.PeriodWrappedSummary
import com.example.aimpwrapped.databinding.ItemWrappedPeriodBinding

data class WrappedPeriodItem(
    val range: PeriodRange,
    val summary: PeriodWrappedSummary
)

class WrappedPeriodAdapter(
    private val onPeriodClick: (WrappedPeriodItem) -> Unit
) : ListAdapter<WrappedPeriodItem, WrappedPeriodAdapter.WrappedViewHolder>(DiffCallback) {

    var sortByDuration: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): WrappedViewHolder {
        val binding = ItemWrappedPeriodBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return WrappedViewHolder(binding, onPeriodClick)
    }

    override fun onBindViewHolder(holder: WrappedViewHolder, position: Int) {
        holder.bind(getItem(position), sortByDuration)
    }

    class WrappedViewHolder(
        private val binding: ItemWrappedPeriodBinding,
        private val onPeriodClick: (WrappedPeriodItem) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: WrappedPeriodItem, sortByDuration: Boolean) {
            val ctx = binding.root.context
            binding.tvWrappedBadge.text = item.range.category.badgeLabel

            val badgeColor = when (item.range.category) {
                PeriodCategory.SEASON -> ContextCompat.getColor(ctx, R.color.wrapped_purple)
                PeriodCategory.MONTH -> ContextCompat.getColor(ctx, R.color.wrapped_green)
                PeriodCategory.YEAR -> ContextCompat.getColor(ctx, R.color.wrapped_gold)
            }
            binding.tvWrappedBadge.setTextColor(badgeColor)

            if (item.range.isOngoing) {
                binding.tvWrappedStatus.text = "• En cours"
                binding.tvWrappedStatus.setTextColor(ContextCompat.getColor(ctx, R.color.wrapped_green))
            } else {
                binding.tvWrappedStatus.text = "• Terminé"
                binding.tvWrappedStatus.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            }

            binding.tvWrappedPeriodTitle.text = item.range.label

            val summary = item.summary
            if (summary.totalPlays == 0) {
                binding.tvWrappedStatsLine.text = "Aucune écoute sur cette période"
                binding.layoutWrappedHighlights.visibility = View.GONE
            } else {
                val dur = WrappedPeriodCalculator.formatDuration(summary.totalDurationMs)
                val plays = if (summary.totalPlays <= 1) "${summary.totalPlays} écoute" else "${summary.totalPlays} écoutes"
                val tracks = if (summary.uniqueTracks <= 1) "${summary.uniqueTracks} titre" else "${summary.uniqueTracks} titres"
                binding.tvWrappedStatsLine.text = "$dur • $plays • $tracks"
                binding.layoutWrappedHighlights.visibility = View.VISIBLE

                val topArtist = if (sortByDuration) {
                    summary.topArtists.maxByOrNull { it.totalDurationMs }
                } else {
                    summary.topArtists.firstOrNull()
                }
                if (topArtist != null) {
                    binding.tvWrappedTopArtist.text = topArtist.artist
                    AlbumArtStorage.bindArtistArt(binding.ivWrappedTopArtistArt, topArtist.artist)
                } else {
                    binding.tvWrappedTopArtist.text = "—"
                }

                val topTrack = if (sortByDuration) {
                    summary.topTracks.maxByOrNull { it.totalDurationMs }
                } else {
                    summary.topTracks.firstOrNull()
                }
                if (topTrack != null) {
                    binding.tvWrappedTopTrack.text = topTrack.title
                    AlbumArtStorage.bindTrackArt(binding.ivWrappedTopTrackArt, topTrack.title, topTrack.artist)
                } else {
                    binding.tvWrappedTopTrack.text = "—"
                }
            }

            binding.root.setOnClickListener {
                onPeriodClick(item)
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<WrappedPeriodItem>() {
        override fun areItemsTheSame(oldItem: WrappedPeriodItem, newItem: WrappedPeriodItem): Boolean {
            return oldItem.range.key == newItem.range.key
        }

        override fun areContentsTheSame(oldItem: WrappedPeriodItem, newItem: WrappedPeriodItem): Boolean {
            return oldItem == newItem
        }
    }
}