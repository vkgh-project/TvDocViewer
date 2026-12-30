package com.tvdocviewer.ui

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.tvdocviewer.R
import com.tvdocviewer.data.BrowserEntry
import com.tvdocviewer.data.StorageHelper
import com.tvdocviewer.databinding.ItemBrowserEntryBinding

class FileBrowserAdapter(
    private val onClick: (BrowserEntry) -> Unit
) : RecyclerView.Adapter<FileBrowserAdapter.ViewHolder>() {

    private var items: List<BrowserEntry> = emptyList()

    fun submitList(newItems: List<BrowserEntry>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemBrowserEntryBinding.inflate(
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
        private val binding: ItemBrowserEntryBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: BrowserEntry) {
            binding.tvEntryName.text = item.displayName
            val ctx = binding.root.context

            val badgeText: String
            val badgeColor: Int
            if (item.isDirectory) {
                badgeText = "DIR"
                badgeColor = ContextCompat.getColor(ctx, R.color.tv_badge_dir)
                binding.tvEntryMeta.text = "Folder"
            } else {
                badgeText = item.format.label
                badgeColor = ContextCompat.getColor(ctx, item.format.badgeColorRes)
                binding.tvEntryMeta.text = "${StorageHelper.formatFileSize(item.sizeBytes)} · ${item.file.parent ?: ""}"
            }

            binding.tvEntryBadge.text = badgeText
            binding.tvEntryBadge.background = GradientDrawable().apply {
                cornerRadius = 14f
                setColor(badgeColor)
            }

            binding.root.setOnClickListener { onClick(item) }
        }
    }
}
