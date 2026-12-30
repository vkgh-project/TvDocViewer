package com.tvdocviewer.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.tvdocviewer.data.StorageHelper
import com.tvdocviewer.databinding.ActivityFileBrowserBinding
import java.io.File

class FileBrowserActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFileBrowserBinding
    private lateinit var adapter: FileBrowserAdapter

    private lateinit var rootDir: File
    private lateinit var currentDir: File

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFileBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val rootPath = intent.getStringExtra(EXTRA_ROOT_PATH)
        val driveLabel = intent.getStringExtra(EXTRA_DRIVE_LABEL) ?: "Files"

        rootDir = if (!rootPath.isNullOrBlank()) {
            File(rootPath)
        } else {
            StorageHelper.detectDrives(this).firstOrNull()?.rootDir ?: File("/storage/emulated/0")
        }
        currentDir = rootDir

        binding.tvDriveTitle.text = driveLabel

        adapter = FileBrowserAdapter { entry ->
            if (entry.isDirectory) {
                navigateTo(entry.file)
            } else {
                openFile(entry.file)
            }
        }

        binding.rvBrowserEntries.layoutManager = LinearLayoutManager(this)
        binding.rvBrowserEntries.adapter = adapter

        binding.btnUpFolder.setOnClickListener {
            if (!goUpDirectory()) {
                finish()
            }
        }

        navigateTo(currentDir)
    }

    private fun navigateTo(dir: File) {
        currentDir = dir
        binding.tvCurrentPath.text = dir.absolutePath
        val entries = StorageHelper.listDirectory(dir)
        adapter.submitList(entries)
        binding.tvEmptyFolder.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        binding.rvBrowserEntries.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE

        if (entries.isNotEmpty()) {
            binding.rvBrowserEntries.post {
                binding.rvBrowserEntries.getChildAt(0)?.requestFocus()
            }
        } else {
            binding.btnUpFolder.requestFocus()
        }
    }

    private fun goUpDirectory(): Boolean {
        val rootCanonical = runCatching { rootDir.canonicalPath }.getOrDefault(rootDir.absolutePath)
        val currCanonical = runCatching { currentDir.canonicalPath }.getOrDefault(currentDir.absolutePath)
        if (currCanonical == rootCanonical) return false
        val parent = currentDir.parentFile ?: return false
        navigateTo(parent)
        return true
    }

    private fun openFile(file: File) {
        val intent = Intent(this, ViewerActivity::class.java).apply {
            putExtra(ViewerActivity.EXTRA_FILE_PATH, file.absolutePath)
        }
        startActivity(intent)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (goUpDirectory()) return true
        }
        return super.onKeyDown(keyCode, event)
    }

    companion object {
        const val EXTRA_ROOT_PATH = "extra_root_path"
        const val EXTRA_DRIVE_LABEL = "extra_drive_label"
    }
}
