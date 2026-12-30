package com.tvdocviewer.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.tvdocviewer.R
import com.tvdocviewer.data.RecentFilesStore
import com.tvdocviewer.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var recentStore: RecentFilesStore
    private lateinit var adapter: RecentFilesAdapter

    private val openDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
                // Some providers do not support persistable permissions; still open normally.
            }
            openInViewer(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        recentStore = RecentFilesStore(this)
        adapter = RecentFilesAdapter { recent ->
            val uri = Uri.parse(recent.uriString)
            openInViewer(uri)
        }

        binding.rvRecentFiles.layoutManager = LinearLayoutManager(this)
        binding.rvRecentFiles.adapter = adapter

        binding.btnOpenFile.setOnClickListener {
            try {
                openDocumentLauncher.launch(
                    arrayOf(
                        "application/pdf",
                        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                        "text/markdown",
                        "text/x-markdown",
                        "text/html",
                        "text/plain",
                        "*/*"
                    )
                )
            } catch (e: Exception) {
                Toast.makeText(this, getString(R.string.error_open_failed), Toast.LENGTH_LONG).show()
            }
        }

        binding.btnClearRecent.setOnClickListener {
            recentStore.clear()
            refreshRecentFiles()
        }

        binding.btnOpenFile.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        refreshRecentFiles()
    }

    private fun refreshRecentFiles() {
        val items = recentStore.getAll()
        adapter.submitList(items)
        binding.tvEmptyRecent.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        binding.rvRecentFiles.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        binding.btnClearRecent.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun openInViewer(uri: Uri) {
        val intent = Intent(this, ViewerActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = uri
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(intent)
    }
}
