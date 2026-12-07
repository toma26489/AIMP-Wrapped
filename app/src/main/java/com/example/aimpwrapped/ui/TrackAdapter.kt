package com.example.aimpwrapped.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.aimpwrapped.AppLocale
import com.example.aimpwrapped.data.TrackEntity
import com.example.aimpwrapped.databinding.ItemTrackBinding
import java.text.SimpleDateFormat
import java.util.Date

class TrackAdapter(
    private val onTrackClick: ((TrackEntity) -> Unit)? = null,
    private val onTrackLongClick: ((TrackEntity) -> Unit)? = null
) : ListAdapter<TrackEntity, TrackAdapter.TrackViewHolder>(DiffCallback) {

    var sortByDuration: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyItemRangeChanged(0, itemCount)
            }
        }

    override fun onCurrentListChanged(
        previousList: MutableList<TrackEntity>,
        currentList: MutableList<TrackEntity>
    ) {
        super.onCurrentListChanged(previousList, currentList)
        if (currentList.isNotEmpty()) {
            notifyItemRangeChanged(0, currentList.size)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TrackViewHolder {
        val binding = ItemTrackBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return TrackViewHolder(binding, onTrackClick, onTrackLongClick)
    }

    override fun onBindViewHolder(holder: TrackViewHolder, position: Int) {
        holder.itemView.animate().cancel()
        holder.itemView.alpha = 1f
        holder.itemView.translationY = 0f
        holder.itemView.visibility = View.VISIBLE
        val actualPos = holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION } ?: position
        holder.bind(getItem(actualPos), actualPos + 1, sortByDuration)
    }

    class TrackViewHolder(
        private val binding: ItemTrackBinding,
        private val onTrackClick: ((TrackEntity) -> Unit)?,
        private val onTrackLongClick: ((TrackEntity) -> Unit)?
    ) : RecyclerView.ViewHolder(binding.root) {

        private fun getDateFormatter() = SimpleDateFormat("d MMM yyyy HH:mm", AppLocale.locale())

        fun bind(item: TrackEntity, rank: Int, sortByDuration: Boolean) {
            binding.tvRank.text = "#$rank"
            binding.tvTrackTitle.text = item.title
            binding.tvTrackArtist.text = AppLocale.displayArtist(item.artist)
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

            val formattedDate = getDateFormatter().format(Date(item.lastPlayedAt))
            val durationStr = WrappedPeriodCalculator.formatDuration(item.totalDurationMs)
            val playsStr = if (AppLocale.isRussian()) {
                "${item.playCount} ${AppLocale.pluralRu(item.playCount, "прослушивание", "прослушивания", "прослушиваний")}"
            } else if (item.playCount <= 1) {
                AppLocale.tr("${item.playCount} play", "${item.playCount} écoute")
            } else {
                AppLocale.tr("${item.playCount} plays", "${item.playCount} écoutes")
            }

            if (sortByDuration) {
                binding.tvPlayCount.text = durationStr
                binding.tvLastPlayed.text = AppLocale.tr(
                    "$playsStr • Last: $formattedDate",
                    "$playsStr • Dernière : $formattedDate",
                    "$playsStr • Посл.: $formattedDate"
                )
            } else {
                binding.tvPlayCount.text = playsStr
                binding.tvLastPlayed.text = AppLocale.tr(
                    "$durationStr • Last: $formattedDate",
                    "$durationStr • Dernière : $formattedDate",
                    "$durationStr • Посл.: $formattedDate"
                )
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