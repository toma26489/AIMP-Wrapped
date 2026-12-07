package com.example.aimpwrapped.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.aimpwrapped.AppLocale
import com.example.aimpwrapped.data.ArtistStat
import com.example.aimpwrapped.databinding.ItemArtistBinding

class ArtistAdapter(
    private val onArtistLongClick: ((ArtistStat) -> Unit)? = null
) : ListAdapter<ArtistStat, ArtistAdapter.ArtistViewHolder>(DiffCallback) {

    var sortByDuration: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyItemRangeChanged(0, itemCount)
            }
        }

    override fun onCurrentListChanged(
        previousList: MutableList<ArtistStat>,
        currentList: MutableList<ArtistStat>
    ) {
        super.onCurrentListChanged(previousList, currentList)
        if (currentList.isNotEmpty()) {
            notifyItemRangeChanged(0, currentList.size)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ArtistViewHolder {
        val binding = ItemArtistBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ArtistViewHolder(binding, onArtistLongClick)
    }

    override fun onBindViewHolder(holder: ArtistViewHolder, position: Int) {
        holder.itemView.animate().cancel()
        holder.itemView.alpha = 1f
        holder.itemView.translationY = 0f
        holder.itemView.visibility = View.VISIBLE
        val actualPos = holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION } ?: position
        holder.bind(getItem(actualPos), actualPos + 1, sortByDuration)
    }

    class ArtistViewHolder(
        private val binding: ItemArtistBinding,
        private val onArtistLongClick: ((ArtistStat) -> Unit)?
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ArtistStat, rank: Int, sortByDuration: Boolean) {
            binding.tvArtistRank.text = "#$rank"
            binding.tvArtistName.text = AppLocale.displayArtist(item.artist)
            AlbumArtStorage.bindArtistArt(binding.ivArtistArt, item.artist)

            binding.root.setOnLongClickListener {
                onArtistLongClick?.invoke(item)
                true
            }

            val trackLabel = if (AppLocale.isRussian()) {
                "${item.trackCount} ${AppLocale.pluralRu(item.trackCount, "трек", "трека", "треков")} ›"
            } else if (item.trackCount <= 1) {
                AppLocale.tr("${item.trackCount} track ›", "${item.trackCount} titre ›")
            } else {
                AppLocale.tr("${item.trackCount} tracks ›", "${item.trackCount} titres ›")
            }

            val durationStr = WrappedPeriodCalculator.formatDuration(item.totalDurationMs)
            val playsStr = if (AppLocale.isRussian()) {
                "${item.totalPlays} ${AppLocale.pluralRu(item.totalPlays, "прослушивание", "прослушивания", "прослушиваний")}"
            } else if (item.totalPlays <= 1) {
                AppLocale.tr("${item.totalPlays} play", "${item.totalPlays} écoute")
            } else {
                AppLocale.tr("${item.totalPlays} plays", "${item.totalPlays} écoutes")
            }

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