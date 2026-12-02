package com.viptv.app.ui.adapter

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.viptv.app.data.model.Provider
import com.viptv.app.data.repository.ChannelRepository
import com.viptv.app.databinding.ItemProviderBinding

class ProviderAdapter(
    private val onToggle: (Provider) -> Unit,
    private val onSync: (Provider) -> Unit,
    private val onEdit: (Provider) -> Unit,
    private val onDelete: (Provider) -> Unit
) : ListAdapter<Provider, ProviderAdapter.ProviderViewHolder>(ProviderDiffCallback()) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ProviderViewHolder {
        val binding = ItemProviderBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ProviderViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ProviderViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ProviderViewHolder(
        private val binding: ItemProviderBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(provider: Provider) {
            val isMainBuiltIn = provider.isMain || 
                provider.m3uUrl == ChannelRepository.DEFAULT_M3U_URL || 
                provider.m3uUrl.contains("ketupatel255", ignoreCase = true)

            binding.tvProviderName.text = provider.name

            // Protect & hide main built-in playlist URL from being exposed in UI
            if (isMainBuiltIn) {
                binding.tvProviderUrl.text = "🔒 Built-in Official Cloud Source (Protected)"
                binding.tvProviderUrl.setTextColor(Color.parseColor("#8000E5FF"))
            } else {
                binding.tvProviderUrl.text = provider.m3uUrl
                binding.tvProviderUrl.setTextColor(Color.parseColor("#80FFFFFF"))
            }

            val channelsText = if (provider.channelCount > 0) {
                "${provider.channelCount} Channels loaded"
            } else {
                "Not synced yet"
            }
            val epgText = if (!provider.epgUrl.isNullOrEmpty()) " • EPG Enabled" else ""
            binding.tvProviderStats.text = "$channelsText$epgText"

            if (isMainBuiltIn) {
                binding.tvProviderBadge.text = "🔒 BUILT-IN"
                binding.tvProviderBadge.setTextColor(Color.parseColor("#00E5FF"))
                binding.btnEditProvider.visibility = View.GONE
                binding.btnDeleteProvider.visibility = View.GONE
                binding.tvProviderLockedNote.visibility = View.VISIBLE
            } else {
                binding.tvProviderBadge.text = "CUSTOM"
                binding.tvProviderBadge.setTextColor(Color.parseColor("#FFD54F"))
                binding.btnEditProvider.visibility = View.VISIBLE
                binding.btnDeleteProvider.visibility = View.VISIBLE
                binding.tvProviderLockedNote.visibility = View.GONE
            }

            if (provider.isEnabled) {
                binding.tvProviderStatusPill.text = "● ACTIVE"
                binding.tvProviderStatusPill.setTextColor(Color.parseColor("#00E676"))
                binding.tvProviderStatusPill.setBackgroundColor(Color.parseColor("#2E00E676"))
                binding.btnToggleProvider.text = "ENABLED"
                binding.btnToggleProvider.setTextColor(
                    androidx.core.content.ContextCompat.getColorStateList(
                        binding.root.context,
                        com.viptv.app.R.color.selector_glass_btn_text
                    )
                )
            } else {
                binding.tvProviderStatusPill.text = "○ DISABLED"
                binding.tvProviderStatusPill.setTextColor(Color.parseColor("#757575"))
                binding.tvProviderStatusPill.setBackgroundColor(Color.parseColor("#2E757575"))
                binding.btnToggleProvider.text = "DISABLED"
                binding.btnToggleProvider.setTextColor(Color.parseColor("#E2E8F0"))
            }

            binding.btnToggleProvider.setOnClickListener {
                onToggle(provider)
            }

            binding.btnSyncProvider.setOnClickListener {
                onSync(provider)
            }

            binding.btnEditProvider.setOnClickListener {
                if (!isMainBuiltIn) {
                    onEdit(provider)
                }
            }

            binding.btnDeleteProvider.setOnClickListener {
                if (!isMainBuiltIn) {
                    onDelete(provider)
                }
            }
        }
    }

    class ProviderDiffCallback : DiffUtil.ItemCallback<Provider>() {
        override fun areItemsTheSame(oldItem: Provider, newItem: Provider): Boolean {
            return oldItem.id == newItem.id
        }

        override fun areContentsTheSame(oldItem: Provider, newItem: Provider): Boolean {
            return oldItem == newItem
        }
    }
}
