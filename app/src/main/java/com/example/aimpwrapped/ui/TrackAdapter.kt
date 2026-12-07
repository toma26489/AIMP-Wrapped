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

        private fun getDateFormatter() = SimpleDateFormat("d MMM yyyy HH:mm", com.example.aimpwrapped.AppLocale.locale())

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

            val formattedDate = getDateFormatter().format(Date(item.lastPlayedAt))
            val durationStr = WrappedPeriodCalculator.formatDuration(item.totalDurationMs)
            val playsStr = if (com.example.aimpwrapped.AppLocale.isRussian()) "${item.playCount} ${com.example.aimpwrapped.AppLocale.pluralRu(item.playCount, "прослушивание", "прослушивания", "прослушиваний")}" else if (item.playCount <= 1) com.example.aimpwrapped.AppLocale.tr("${item.playCount} play", "${item.playCount} écoute") else com.example.aimpwrapped.AppLocale.tr("${item.playCount} plays", "${item.playCount} écoutes")

            if (sortByDuration) {
                binding.tvPlayCount.text = durationStr
                binding.tvLastPlayed.text = com.example.aimpwrapped.AppLocale.tr("$playsStr • Last: $formattedDate", "$playsStr • Dernière : $formattedDate", "$playsStr • Посл.: $formattedDate")
            } else {
                binding.tvPlayCount.text = playsStr
                binding.tvLastPlayed.text = com.example.aimpwrapped.AppLocale.tr("$durationStr • Last: $formattedDate", "$durationStr • Dernière : $formattedDate", "$durationStr • Посл.: $formattedDate")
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