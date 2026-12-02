package com.viptv.app.ui.adapter

import android.graphics.Color
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.viptv.app.R
import com.viptv.app.databinding.ItemManageCategoryBinding

data class ManageCategoryItem(
    val name: String,
    val channelCount: Int,
    val isHidden: Boolean
)

class ManageCategoryAdapter(
    private val onToggleCategory: (ManageCategoryItem) -> Unit
) : ListAdapter<ManageCategoryItem, ManageCategoryAdapter.ManageCategoryViewHolder>(DiffCallback) {

    object DiffCallback : DiffUtil.ItemCallback<ManageCategoryItem>() {
        override fun areItemsTheSame(oldItem: ManageCategoryItem, newItem: ManageCategoryItem): Boolean {
            return oldItem.name.equals(newItem.name, ignoreCase = true)
        }

        override fun areContentsTheSame(oldItem: ManageCategoryItem, newItem: ManageCategoryItem): Boolean {
            return oldItem == newItem
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ManageCategoryViewHolder {
        val binding = ItemManageCategoryBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ManageCategoryViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ManageCategoryViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ManageCategoryViewHolder(
        private val binding: ItemManageCategoryBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            binding.root.setOnFocusChangeListener { view, hasFocus ->
                if (hasFocus) {
                    view.animate().scaleX(1.015f).scaleY(1.015f).alpha(1.0f).setDuration(90).start()
                } else {
                    val hiddenAlpha = if (binding.tvManageCategoryStatus.text.contains("HIDDEN")) 0.60f else 1.0f
                    view.animate().scaleX(1.0f).scaleY(1.0f).alpha(hiddenAlpha).setDuration(90).start()
                }
            }
        }

        fun bind(item: ManageCategoryItem) {
            binding.tvManageCategoryName.text = item.name
            binding.tvManageCategoryCount.text = "${item.channelCount} Channels"

            val lower = item.name.lowercase()
            val iconRes = when {
                lower.contains("news") -> R.drawable.ic_cat_news
                lower.contains("sport") || lower.contains("cricket") -> R.drawable.ic_cat_sports
                lower.contains("movie") || lower.contains("cinema") -> R.drawable.ic_cat_movies
                lower.contains("music") -> R.drawable.ic_cat_music
                lower.contains("kid") -> R.drawable.ic_cat_kids
                lower.contains("lifestyle") -> R.drawable.ic_cat_lifestyle
                lower.contains("international") -> R.drawable.ic_cat_international
                lower.contains("religious") || lower.contains("devotion") -> R.drawable.ic_cat_devotional
                else -> R.drawable.ic_cat_entertainment
            }
            binding.ivManageCategoryIcon.setImageResource(iconRes)

            if (item.isHidden) {
                binding.tvManageCategoryStatus.text = "🚫 HIDDEN"
                binding.tvManageCategoryStatus.setTextColor(Color.parseColor("#FCA5A5"))
                binding.tvManageCategoryName.setTextColor(Color.parseColor("#94A3B8"))
                binding.root.alpha = if (binding.root.hasFocus()) 1.0f else 0.60f
            } else {
                binding.tvManageCategoryStatus.text = "👁️ VISIBLE"
                binding.tvManageCategoryStatus.setTextColor(Color.parseColor("#00E5FF"))
                binding.tvManageCategoryName.setTextColor(Color.WHITE)
                binding.root.alpha = 1.0f
            }

            binding.root.setOnClickListener {
                onToggleCategory(item)
            }
        }
    }
}
