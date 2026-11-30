package com.viptv.app.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.viptv.app.R
import com.viptv.app.data.model.Channel
import com.viptv.app.databinding.ItemChannelQuickBinding

class QuickChannelAdapter(
    private val onChannelClick: (Channel) -> Unit,
    private val onChannelLongClick: (Channel) -> Unit
) : ListAdapter<Channel, QuickChannelAdapter.ChannelViewHolder>(ChannelDiffCallback()) {

    private var programMap: Map<Int, String> = emptyMap()

    fun setPrograms(map: Map<Int, String>) {
        programMap = map
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelViewHolder {
        val binding = ItemChannelQuickBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ChannelViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ChannelViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ChannelViewHolder(
        private val binding: ItemChannelQuickBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            binding.root.setOnClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION && position in 0 until currentList.size) {
                    onChannelClick(getItem(position))
                }
            }

            binding.root.setOnLongClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION && position in 0 until currentList.size) {
                    onChannelLongClick(getItem(position))
                    true
                } else {
                    false
                }
            }

            // TV Focus Elevation & Scale
            binding.root.setOnFocusChangeListener { view, hasFocus ->
                if (hasFocus) {
                    view.animate().scaleX(1.03f).scaleY(1.03f).setDuration(120).start()
                } else {
                    view.animate().scaleX(1.0f).scaleY(1.0f).setDuration(120).start()
                }
            }
        }

        fun bind(channel: Channel) {
            binding.tvItemChannelNumber.text = channel.channelNumber.toString()
            binding.tvItemChannelName.text = channel.name

            val prog = programMap[channel.channelNumber]
            if (!prog.isNullOrEmpty()) {
                binding.tvItemChannelProgram.text = prog
                binding.tvItemChannelProgram.visibility = View.VISIBLE
            } else {
                binding.tvItemChannelProgram.visibility = View.GONE
            }

            // Load channel logo
            if (channel.logoUrl.isNotEmpty()) {
                binding.ivItemChannelLogo.load(channel.logoUrl) {
                    crossfade(true)
                    placeholder(R.drawable.logo_viptv)
                    error(R.drawable.logo_viptv)
                }
            } else {
                binding.ivItemChannelLogo.setImageResource(R.drawable.logo_viptv)
            }

            // Favorite star
            if (channel.isFavorite) {
                binding.ivItemFavorite.setImageResource(R.drawable.ic_star_filled)
                binding.ivItemFavorite.visibility = View.VISIBLE
            } else {
                binding.ivItemFavorite.visibility = View.GONE
            }
        }
    }

    class ChannelDiffCallback : DiffUtil.ItemCallback<Channel>() {
        override fun areItemsTheSame(oldItem: Channel, newItem: Channel): Boolean {
            return oldItem.id == newItem.id
        }

        override fun areContentsTheSame(oldItem: Channel, newItem: Channel): Boolean {
            return oldItem == newItem
        }
    }
}
