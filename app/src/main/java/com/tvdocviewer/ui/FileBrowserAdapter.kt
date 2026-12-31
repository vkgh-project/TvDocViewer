package com.tvdocviewer.ui

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.tvdocviewer.R
import com.tvdocviewer.data.BrowserEntry
import com.tvdocviewer.databinding.ItemBrowserEntryBinding

class FileBrowserAdapter(
    private val onClick: (BrowserEntry) -> Unit
) : ListAdapter<BrowserEntry, FileBrowserAdapter.ViewHolder>(DIFF_CALLBACK) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemBrowserEntryBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(
        private val binding: ItemBrowserEntryBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private val badgeDrawable = GradientDrawable().apply { cornerRadius = 14f }
        private var boundItem: BrowserEntry? = null

        init {
            binding.tvEntryBadge.background = badgeDrawable
            binding.root.setOnClickListener {
                boundItem?.let(onClick)
            }
        }

        fun bind(item: BrowserEntry) {
            boundItem = item
            binding.tvEntryName.text = item.displayName
            binding.tvEntryMeta.text = item.formattedMeta
            val ctx = binding.root.context

            val badgeColor = if (item.isDirectory) {
                binding.tvEntryBadge.text = "DIR"
                ContextCompat.getColor(ctx, R.color.tv_badge_dir)
            } else {
                binding.tvEntryBadge.text = item.format.label
                ContextCompat.getColor(ctx, item.format.badgeColorRes)
            }
            badgeDrawable.setColor(badgeColor)
        }
    }

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<BrowserEntry>() {
            override fun areItemsTheSame(oldItem: BrowserEntry, newItem: BrowserEntry): Boolean {
                return oldItem.file.absolutePath == newItem.file.absolutePath
            }

            override fun areContentsTheSame(oldItem: BrowserEntry, newItem: BrowserEntry): Boolean {
                return oldItem == newItem
            }
        }
    }
}
