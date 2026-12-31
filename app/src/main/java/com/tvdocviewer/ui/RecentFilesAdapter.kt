package com.tvdocviewer.ui

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.tvdocviewer.data.RecentFile
import com.tvdocviewer.databinding.ItemRecentFileBinding

class RecentFilesAdapter(
    private val onClick: (RecentFile) -> Unit
) : ListAdapter<RecentFile, RecentFilesAdapter.ViewHolder>(DIFF_CALLBACK) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemRecentFileBinding.inflate(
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
        private val binding: ItemRecentFileBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private val badgeDrawable = GradientDrawable().apply { cornerRadius = 16f }
        private var boundItem: RecentFile? = null

        init {
            binding.tvFormatBadge.background = badgeDrawable
            binding.root.setOnClickListener {
                boundItem?.let(onClick)
            }
        }

        fun bind(item: RecentFile) {
            boundItem = item
            binding.tvFileName.text = item.displayName
            binding.tvFileUri.text = item.uriString
            binding.tvFormatBadge.text = item.format.label
            badgeDrawable.setColor(
                ContextCompat.getColor(binding.root.context, item.format.badgeColorRes)
            )
        }
    }

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<RecentFile>() {
            override fun areItemsTheSame(oldItem: RecentFile, newItem: RecentFile): Boolean {
                return oldItem.uriString == newItem.uriString
            }

            override fun areContentsTheSame(oldItem: RecentFile, newItem: RecentFile): Boolean {
                return oldItem == newItem
            }
        }
    }
}
