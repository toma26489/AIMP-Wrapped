package com.example.aimpwrapped.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.aimpwrapped.data.ArtistStat
import com.example.aimpwrapped.databinding.ItemArtistBinding

class ArtistAdapter(
    private val onArtistLongClick: ((ArtistStat) -> Unit)? = null
) : ListAdapter<ArtistStat, ArtistAdapter.ArtistViewHolder>(DiffCallback) {

    var sortByDuration: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ArtistViewHolder {
        val binding = ItemArtistBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ArtistViewHolder(binding, onArtistLongClick)
    }

    override fun onBindViewHolder(holder: ArtistViewHolder, position: Int) {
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

    class ArtistViewHolder(
        private val binding: ItemArtistBinding,
        private val onArtistLongClick: ((ArtistStat) -> Unit)?
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ArtistStat, rank: Int, sortByDuration: Boolean) {
            binding.tvArtistRank.text = "#$rank"
            binding.tvArtistName.text = item.artist
            AlbumArtStorage.bindArtistArt(binding.ivArtistArt, item.artist)

            binding.root.setOnLongClickListener {
                onArtistLongClick?.invoke(item)
                true
            }

            val trackLabel = if (com.example.aimpwrapped.AppLocale.isRussian()) "${item.trackCount} ${com.example.aimpwrapped.AppLocale.pluralRu(item.trackCount, "трек", "трека", "треков")} ›" else if (item.trackCount <= 1) com.example.aimpwrapped.AppLocale.tr("${item.trackCount} track ›", "${item.trackCount} titre ›") else com.example.aimpwrapped.AppLocale.tr("${item.trackCount} tracks ›", "${item.trackCount} titres ›")
            val durationStr = WrappedPeriodCalculator.formatDuration(item.totalDurationMs)
            val playsStr = if (com.example.aimpwrapped.AppLocale.isRussian()) "${item.totalPlays} ${com.example.aimpwrapped.AppLocale.pluralRu(item.totalPlays, "прослушивание", "прослушивания", "прослушиваний")}" else if (item.totalPlays <= 1) com.example.aimpwrapped.AppLocale.tr("${item.totalPlays} play", "${item.totalPlays} écoute") else com.example.aimpwrapped.AppLocale.tr("${item.totalPlays} plays", "${item.totalPlays} écoutes")

            if (sortByDuration) {
                binding.tvArtistTotalPlays.text = durationStr
                binding.tvArtistDetails.text = "$playsStr • $trackLabel"
            } else {
                binding.tvArtistTotalPlays.text = playsStr
                binding.tvArtistDetails.text = "$durationStr • $trackLabel"
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<ArtistStat>() {
        override fun areItemsTheSame(oldItem: ArtistStat, newItem: ArtistStat): Boolean {
            return oldItem.artist == newItem.artist
        }

        override fun areContentsTheSame(oldItem: ArtistStat, newItem: ArtistStat): Boolean {
            return oldItem == newItem
        }
    }
}