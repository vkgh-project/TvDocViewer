package com.tvdocviewer.ui

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.tvdocviewer.data.RecentFile
import com.tvdocviewer.databinding.ItemRecentFileBinding

class RecentFilesAdapter(
    private val onClick: (RecentFile) -> Unit
) : RecyclerView.Adapter<RecentFilesAdapter.ViewHolder>() {

    private var items: List<RecentFile> = emptyList()

    fun submitList(newItems: List<RecentFile>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemRecentFileBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class ViewHolder(
        private val binding: ItemRecentFileBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: RecentFile) {
            binding.tvFileName.text = item.displayName
            binding.tvFileUri.text = item.uriString
            binding.tvFormatBadge.text = item.format.label

            val badgeBg = GradientDrawable().apply {
                cornerRadius = 16f
                setColor(ContextCompat.getColor(binding.root.context, item.format.badgeColorRes))
            }
            binding.tvFormatBadge.background = badgeBg

            binding.root.setOnClickListener { onClick(item) }
        }
    }
}
