package com.tvdocviewer.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.tvdocviewer.data.StorageHelper
import com.tvdocviewer.databinding.ActivityFileBrowserBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class FileBrowserActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFileBrowserBinding
    private lateinit var adapter: FileBrowserAdapter

    private val scope = CoroutineScope(Dispatchers.Main + Job())
    private var navJob: Job? = null

    private var rootDir: File = File("/storage/emulated/0")
    private var rootCanonical: String = "/storage/emulated/0"
    private var currentDir: File = rootDir

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFileBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val rootPath = intent.getStringExtra(EXTRA_ROOT_PATH)
        val driveLabel = intent.getStringExtra(EXTRA_DRIVE_LABEL) ?: "Files"
        binding.tvDriveTitle.text = driveLabel

        adapter = FileBrowserAdapter { entry ->
            if (entry.isDirectory) {
                navigateTo(entry.file)
            } else {
                openFile(entry.file)
            }
        }

        binding.rvBrowserEntries.setHasFixedSize(true)
        binding.rvBrowserEntries.layoutManager = LinearLayoutManager(this)
        binding.rvBrowserEntries.adapter = adapter

        binding.btnUpFolder.setOnClickListener {
            if (!goUpDirectory()) {
                finish()
            }
        }

        scope.launch {
            val resolvedRoot = withContext(Dispatchers.IO) {
                val r = if (!rootPath.isNullOrBlank()) {
                    File(rootPath)
                } else {
                    StorageHelper.detectDrives(this@FileBrowserActivity).firstOrNull()?.rootDir
                        ?: File("/storage/emulated/0")
                }
                val canonical = runCatching { r.canonicalPath }.getOrDefault(r.absolutePath)
                r to canonical
            }
            rootDir = resolvedRoot.first
            rootCanonical = resolvedRoot.second
            navigateTo(rootDir)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun navigateTo(dir: File) {
        currentDir = dir
        binding.tvCurrentPath.text = dir.absolutePath

        navJob?.cancel()
        navJob = scope.launch {
            val entries = withContext(Dispatchers.IO) {
                StorageHelper.listDirectory(dir)
            }
            adapter.submitList(entries) {
                if (entries.isNotEmpty()) {
                    binding.rvBrowserEntries.scrollToPosition(0)
                    binding.rvBrowserEntries.post {
                        binding.rvBrowserEntries.getChildAt(0)?.requestFocus()
                    }
                } else {
                    binding.btnUpFolder.requestFocus()
                }
            }
            binding.tvEmptyFolder.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
            binding.rvBrowserEntries.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun goUpDirectory(): Boolean {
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
