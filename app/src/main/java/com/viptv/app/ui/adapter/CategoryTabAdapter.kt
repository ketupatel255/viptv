package com.viptv.app.ui.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.viptv.app.databinding.ItemCategoryTabBinding

class CategoryTabAdapter(
    private val categories: List<String>,
    private var selectedIndex: Int = 0,
    private val onCategorySelected: (String) -> Unit
) : RecyclerView.Adapter<CategoryTabAdapter.CategoryViewHolder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CategoryViewHolder {
        val binding = ItemCategoryTabBinding.inflate(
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

    fun setSelectedCategory(category: String) {
        val index = categories.indexOf(category)
        if (index != -1 && index != selectedIndex) {
            val oldIndex = selectedIndex
            selectedIndex = index
            notifyItemChanged(oldIndex)
            notifyItemChanged(selectedIndex)
        }
    }

    inner class CategoryViewHolder(
        private val binding: ItemCategoryTabBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            binding.root.setOnClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) {
                    val old = selectedIndex
                    selectedIndex = position
                    notifyItemChanged(old)
                    notifyItemChanged(selectedIndex)
                    onCategorySelected(categories[position])
                }
            }

            binding.root.setOnFocusChangeListener { view, hasFocus ->
                if (hasFocus) {
                    view.animate().scaleX(1.08f).scaleY(1.08f).setDuration(100).start()
                } else {
                    view.animate().scaleX(1.0f).scaleY(1.0f).setDuration(100).start()
                }
            }
        }

        fun bind(category: String, isSelected: Boolean) {
            binding.tvCategoryName.text = category
            binding.tvCategoryName.isSelected = isSelected
        }
    }
}
