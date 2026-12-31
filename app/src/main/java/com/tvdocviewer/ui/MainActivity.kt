package com.tvdocviewer.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.tvdocviewer.R
import com.tvdocviewer.data.BrowserEntry
import com.tvdocviewer.data.RecentFilesStore
import com.tvdocviewer.data.StorageDrive
import com.tvdocviewer.data.StorageHelper
import com.tvdocviewer.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var recentStore: RecentFilesStore
    private lateinit var recentAdapter: RecentFilesAdapter
    private lateinit var usbFilesAdapter: FileBrowserAdapter

    private val scope = CoroutineScope(Dispatchers.Main + Job())
    private var refreshJob: Job? = null
    private var detectedDrives: List<StorageDrive> = emptyList()

    private val legacyPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshAll()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        recentStore = RecentFilesStore(this)
        binding.tvAppVersion.text = readAppVersionLabel()

        recentAdapter = RecentFilesAdapter { recent ->
            openUriInViewer(Uri.parse(recent.uriString))
        }
        binding.rvRecentFiles.setHasFixedSize(true)
        binding.rvRecentFiles.layoutManager = LinearLayoutManager(this)
        binding.rvRecentFiles.adapter = recentAdapter

        usbFilesAdapter = FileBrowserAdapter { entry: BrowserEntry ->
            if (entry.isDirectory) {
                openDriveBrowser(
                    StorageDrive(
                        label = entry.displayName,
                        rootDir = entry.file,
                        isUsb = true
                    )
                )
            } else {
                openLocalFileInViewer(entry.file.absolutePath)
            }
        }
        binding.rvUsbFiles.setHasFixedSize(true)
        binding.rvUsbFiles.layoutManager = LinearLayoutManager(this)
        binding.rvUsbFiles.adapter = usbFilesAdapter

        binding.btnOpenFile.setOnClickListener {
            if (!ensureStorageAccess()) return@setOnClickListener
            val targetDrive = detectedDrives.firstOrNull()
            if (targetDrive != null) {
                openDriveBrowser(targetDrive)
            } else {
                Toast.makeText(this, getString(R.string.error_open_failed), Toast.LENGTH_LONG).show()
            }
        }

        binding.btnRefreshDrives.setOnClickListener {
            refreshAll()
        }

        binding.btnGrantAccess.setOnClickListener {
            requestStoragePermission()
        }

        binding.btnClearRecent.setOnClickListener {
            scope.launch(Dispatchers.IO) {
                recentStore.clear()
                withContext(Dispatchers.Main) { showRecentFiles() }
            }
        }

        binding.btnOpenFile.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        refreshAll()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun ensureStorageAccess(): Boolean {
        if (StorageHelper.hasStoragePermission(this)) return true
        requestStoragePermission()
        return false
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startActivity(StorageHelper.buildManageStorageIntent(this))
            } catch (_: Exception) {
                Toast.makeText(
                    this,
                    getString(R.string.permission_settings_unavailable),
                    Toast.LENGTH_LONG
                ).show()
            }
        } else {
            legacyPermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun refreshAll() {
        val hasPerm = StorageHelper.hasStoragePermission(this)
        binding.permissionBanner.visibility = if (hasPerm) View.GONE else View.VISIBLE

        refreshJob?.cancel()
        refreshJob = scope.launch {
            val drives = withContext(Dispatchers.IO) {
                StorageHelper.detectDrives(this@MainActivity)
            }
            detectedDrives = drives
            renderDriveButtons(drives)

            val primaryUsb = drives.firstOrNull { it.isUsb }
            if (primaryUsb != null && hasPerm) {
                loadUsbDriveFiles(primaryUsb)
            } else {
                showRecentFiles()
            }
        }
    }

    private fun renderDriveButtons(drives: List<StorageDrive>) {
        binding.drivesContainer.removeAllViews()
        val density = resources.displayMetrics.density
        val marginPx = (12 * density).toInt()
        val padH = (18 * density).toInt()
        val heightPx = (44 * density).toInt()

        drives.forEach { drive ->
            val btn = Button(this).apply {
                text = if (drive.isUsb) "● ${drive.label}" else drive.label
                isAllCaps = false
                textSize = 15f
                setTextColor(ContextCompat.getColor(context, R.color.tv_text_primary))
                background = ContextCompat.getDrawable(context, R.drawable.bg_tv_button)
                isFocusable = true
                setPadding(padH, 0, padH, 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    heightPx
                ).apply { marginEnd = marginPx }

                setOnClickListener {
                    if (!ensureStorageAccess()) return@setOnClickListener
                    openDriveBrowser(drive)
                }
            }
            binding.drivesContainer.addView(btn)
        }

        val recentBtn = Button(this).apply {
            text = getString(R.string.recent_files_header)
            isAllCaps = false
            textSize = 15f
            setTextColor(ContextCompat.getColor(context, R.color.tv_accent))
            background = ContextCompat.getDrawable(context, R.drawable.bg_tv_button)
            isFocusable = true
            setPadding(padH, 0, padH, 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                heightPx
            )
            setOnClickListener { showRecentFiles() }
        }
        binding.drivesContainer.addView(recentBtn)
    }

    private suspend fun loadUsbDriveFiles(drive: StorageDrive) {
        binding.tvListHeader.text = "${drive.label} — ${drive.rootDir.absolutePath}"
        binding.rvRecentFiles.visibility = View.GONE
        binding.btnClearRecent.visibility = View.GONE

        val files = withContext(Dispatchers.IO) {
            val deepFiles = StorageHelper.collectSupportedFiles(drive.rootDir)
            if (deepFiles.isNotEmpty()) deepFiles else StorageHelper.listDirectory(drive.rootDir)
        }

        usbFilesAdapter.submitList(files)
        if (files.isEmpty()) {
            binding.tvEmptyState.text = getString(R.string.no_usb_files)
            binding.tvEmptyState.visibility = View.VISIBLE
            binding.rvUsbFiles.visibility = View.GONE
        } else {
            binding.tvEmptyState.visibility = View.GONE
            binding.rvUsbFiles.visibility = View.VISIBLE
        }
    }

    private fun showRecentFiles() {
        binding.tvListHeader.text = getString(R.string.recent_files_header)
        binding.rvUsbFiles.visibility = View.GONE

        scope.launch {
            val items = withContext(Dispatchers.IO) { recentStore.getAll() }
            recentAdapter.submitList(items)
            binding.tvEmptyState.text = getString(R.string.no_recent_files)
            binding.tvEmptyState.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            binding.rvRecentFiles.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
            binding.btnClearRecent.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun openDriveBrowser(drive: StorageDrive) {
        val intent = Intent(this, FileBrowserActivity::class.java).apply {
            putExtra(FileBrowserActivity.EXTRA_ROOT_PATH, drive.rootDir.absolutePath)
            putExtra(FileBrowserActivity.EXTRA_DRIVE_LABEL, drive.label)
        }
        startActivity(intent)
    }

    private fun openLocalFileInViewer(filePath: String) {
        val intent = Intent(this, ViewerActivity::class.java).apply {
            putExtra(ViewerActivity.EXTRA_FILE_PATH, filePath)
        }
        startActivity(intent)
    }

    private fun readAppVersionLabel(): String {
        return runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(
                    packageName,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            "v${info.versionName}"
        }.getOrDefault("")
    }

    private fun openUriInViewer(uri: Uri) {
        if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
            openLocalFileInViewer(uri.path!!)
            return
        }
        val intent = Intent(this, ViewerActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = uri
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(intent)
    }
}
