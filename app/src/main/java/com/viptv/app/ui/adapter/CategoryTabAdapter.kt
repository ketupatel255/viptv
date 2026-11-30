package com.viptv.app.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.viptv.app.databinding.ItemCategoryVerticalBinding

data class CategoryItem(
    val name: String,
    val count: Int
)

class CategoryTabAdapter(
    private var categories: List<CategoryItem>,
    private var selectedIndex: Int = 0,
    private val onCategoryFocused: (CategoryItem) -> Unit,
    private val onCategoryClicked: (CategoryItem) -> Unit
) : RecyclerView.Adapter<CategoryTabAdapter.CategoryViewHolder>() {

    private var attachedRecyclerView: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRecyclerView = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        attachedRecyclerView = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CategoryViewHolder {
        val binding = ItemCategoryVerticalBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return CategoryViewHolder(binding)
    }

    override fun onBindViewHolder(holder: CategoryViewHolder, position: Int) {
        holder.bind(categories[position], position == selectedIndex)
    }

    override fun getItemCount(): Int = categories.size

    fun updateCategories(newCategories: List<CategoryItem>) {
        this.categories = newCategories
        val rv = attachedRecyclerView
        if (rv != null) {
            rv.post {
                try {
                    if (!rv.isComputingLayout) {
                        notifyDataSetChanged()
                    } else {
                        rv.post {
                            try {
                                notifyDataSetChanged()
                            } catch (e: Exception) {
                                // ignore
                            }
                        }
                    }
                } catch (e: Exception) {
                    // ignore
                }
            }
        } else {
            notifyDataSetChanged()
        }
    }

    fun setSelectedCategory(categoryName: String) {
        val index = categories.indexOfFirst { it.name.equals(categoryName, ignoreCase = true) }
        if (index != -1 && index != selectedIndex) {
            val oldIndex = selectedIndex
            selectedIndex = index
            val rv = attachedRecyclerView
            if (rv != null) {
                rv.post {
                    try {
                        if (!rv.isComputingLayout) {
                            notifyItemChanged(oldIndex)
                            notifyItemChanged(selectedIndex)
                        } else {
                            rv.post {
                                try {
                                    notifyItemChanged(oldIndex)
                                    notifyItemChanged(selectedIndex)
                                } catch (e: Exception) {
                                    // ignore
                                }
                            }
                        }
                    } catch (e: Exception) {
                        // ignore
                    }
                }
            } else {
                notifyItemChanged(oldIndex)
                notifyItemChanged(selectedIndex)
            }
        }
    }

    fun getSelectedIndex(): Int = selectedIndex

    inner class CategoryViewHolder(
        private val binding: ItemCategoryVerticalBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            binding.root.setOnClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION && position in categories.indices) {
                    val old = selectedIndex
                    selectedIndex = position

                    val rv = attachedRecyclerView
                    rv?.findViewHolderForAdapterPosition(old)?.itemView?.isSelected = false
                    binding.root.isSelected = true

                    onCategoryClicked(categories[position])
                }
            }

            binding.root.setOnFocusChangeListener { view, hasFocus ->
                if (hasFocus) {
                    val position = bindingAdapterPosition
                    if (position != RecyclerView.NO_POSITION && position in categories.indices && position != selectedIndex) {
                        val old = selectedIndex
                        selectedIndex = position

                        val rv = attachedRecyclerView
                        rv?.findViewHolderForAdapterPosition(old)?.itemView?.isSelected = false
                        view.isSelected = true

                        onCategoryFocused(categories[position])
                    }
                    view.animate().scaleX(1.04f).scaleY(1.04f).setDuration(100).start()
                } else {
                    view.animate().scaleX(1.0f).scaleY(1.0f).setDuration(100).start()
                }
            }
        }

        fun bind(category: CategoryItem, isSelected: Boolean) {
            binding.tvCategoryTitle.text = category.name

            // Hide count badge for Settings or empty categories (clean STB style)
            val isSettings = category.name.contains("setting", ignoreCase = true)
            if (isSettings || category.count <= 0) {
                binding.tvCategoryCount.visibility = View.GONE
            } else {
                binding.tvCategoryCount.visibility = View.VISIBLE
                binding.tvCategoryCount.text = category.count.toString()
            }

            binding.root.isSelected = isSelected

            // Set iconic category symbol (Image 2 style)
            val lower = category.name.lowercase()
            val iconRes = when {
                lower.contains("music") -> com.viptv.app.R.drawable.ic_cat_music
                lower.contains("news") -> com.viptv.app.R.drawable.ic_cat_news
                lower.contains("sport") -> com.viptv.app.R.drawable.ic_cat_sports
                lower.contains("international") -> com.viptv.app.R.drawable.ic_cat_international
                lower.contains("spiritual") || lower.contains("devotional") -> com.viptv.app.R.drawable.ic_cat_devotional
                lower.contains("kid") -> com.viptv.app.R.drawable.ic_cat_kids
                lower.contains("movie") || lower.contains("cinema") -> com.viptv.app.R.drawable.ic_cat_movies
                lower.contains("lifestyle") || lower.contains("culture") -> com.viptv.app.R.drawable.ic_cat_lifestyle
                lower.contains("setting") -> com.viptv.app.R.drawable.ic_cat_settings
                lower.contains("favorite") -> com.viptv.app.R.drawable.ic_star_filled
                else -> com.viptv.app.R.drawable.ic_cat_entertainment
            }
            binding.ivCategoryIcon.setImageResource(iconRes)
        }
    }
}
