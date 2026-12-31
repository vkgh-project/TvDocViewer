package com.tvdocviewer.data

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.tvdocviewer.model.DocFormat
import java.io.File
import java.util.Locale

data class StorageDrive(
    val label: String,
    val rootDir: File,
    val isUsb: Boolean
)

data class BrowserEntry(
    val file: File,
    val displayName: String,
    val isDirectory: Boolean,
    val format: DocFormat,
    val sizeBytes: Long,
    val formattedMeta: String = ""
)

object StorageHelper {

    fun hasStoragePermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun buildManageStorageIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val appSpecific = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}")
            )
            if (appSpecific.resolveActivity(context.packageManager) != null) {
                return appSpecific
            }
            val general = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            if (general.resolveActivity(context.packageManager) != null) {
                return general
            }
        }
        return Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        )
    }

    /**
     * Detects connected USB drives (including sda1 / sda2 mount points across Android TV firmwares)
     * as well as Internal Storage. USB drives are returned first.
     */
    fun detectDrives(context: Context): List<StorageDrive> {
        val seenPaths = LinkedHashSet<String>()
        val usbDrives = mutableListOf<StorageDrive>()
        val internalDrives = mutableListOf<StorageDrive>()

        fun addCandidate(dir: File, labelHint: String?, forceUsb: Boolean) {
            if (!dir.exists() || !dir.isDirectory) return
            val canonical = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            if (!seenPaths.add(canonical)) return

            val lower = canonical.lowercase()
            val name = dir.name
            val isSda = lower.contains("sda1") || lower.contains("sda2") ||
                lower.contains("sdb1") || lower.contains("sdb2")
            val isUsb = forceUsb || isSda || (
                !lower.startsWith("/storage/emulated") &&
                    !lower.equals("/sdcard", ignoreCase = true)
                )

            val label = when {
                lower.contains("sda1") -> "USB (SDA1)"
                lower.contains("sda2") -> "USB (SDA2)"
                !labelHint.isNullOrBlank() -> if (isUsb) "USB: $labelHint" else labelHint
                isUsb -> "USB ($name)"
                else -> "Internal Storage"
            }

            val drive = StorageDrive(label = label, rootDir = dir, isUsb = isUsb)
            if (isUsb) usbDrives.add(drive) else internalDrives.add(drive)
        }

        // 1. Explicit SDA1 / SDA2 & common Android TV USB mount paths
        val explicitPaths = listOf(
            "/storage/sda1",
            "/storage/sda2",
            "/storage/SDA1",
            "/storage/SDA2",
            "/mnt/sda1",
            "/mnt/sda2",
            "/mnt/usb/sda1",
            "/mnt/usb/sda2",
            "/mnt/usb_storage/sda1",
            "/mnt/usb_storage/sda2",
            "/mnt/media_rw/sda1",
            "/mnt/media_rw/sda2"
        )
        explicitPaths.forEach { path -> addCandidate(File(path), null, forceUsb = true) }

        // 2. Android StorageManager API (standard on Android 11–14 TVs)
        val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
        if (sm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            sm.storageVolumes.forEach { vol ->
                val dir = vol.directory ?: return@forEach
                val desc = runCatching { vol.getDescription(context) }.getOrNull()
                addCandidate(dir, desc, forceUsb = vol.isRemovable)
            }
        }

        // 3. Scan /storage, /mnt/media_rw, /mnt/usb, /mnt/usb_storage for mounted USB volumes
        val scanRoots = listOf("/storage", "/mnt/media_rw", "/mnt/usb", "/mnt/usb_storage")
        val ignoredNames = setOf("emulated", "self", "knox-emulated", "enc_emulated")
        scanRoots.forEach { rootPath ->
            val root = File(rootPath)
            root.listFiles()?.forEach { child ->
                if (child.isDirectory && child.name.lowercase() !in ignoredNames) {
                    addCandidate(child, null, forceUsb = true)
                }
            }
        }

        // 4. Fallback: primary external storage (/storage/emulated/0)
        addCandidate(Environment.getExternalStorageDirectory(), "Internal Storage", forceUsb = false)

        return usbDrives + internalDrives
    }

    /**
     * Lists subdirectories and supported document files (.pdf, .pptx, .md, .html) inside [dir].
     */
    fun listDirectory(dir: File): List<BrowserEntry> {
        val raw = dir.listFiles() ?: return emptyList()
        val folders = mutableListOf<BrowserEntry>()
        val docs = mutableListOf<BrowserEntry>()

        for (file in raw) {
            if (file.name.startsWith(".")) continue
            if (file.isDirectory) {
                folders.add(
                    BrowserEntry(
                        file = file,
                        displayName = file.name,
                        isDirectory = true,
                        format = DocFormat.UNKNOWN,
                        sizeBytes = 0L,
                        formattedMeta = "Folder"
                    )
                )
            } else {
                val format = detectFormatFromName(file.name)
                if (format != DocFormat.UNKNOWN) {
                    val size = file.length()
                    docs.add(
                        BrowserEntry(
                            file = file,
                            displayName = file.name,
                            isDirectory = false,
                            format = format,
                            sizeBytes = size,
                            formattedMeta = "${formatFileSize(size)} · ${file.parent ?: ""}"
                        )
                    )
                }
            }
        }

        folders.sortBy { it.displayName.lowercase() }
        docs.sortBy { it.displayName.lowercase() }
        return folders + docs
    }

    /**
     * Recursively collects supported document files inside a USB drive (up to [maxDepth] and [maxFiles])
     * so users immediately see playable files even if they're inside subfolders on SDA1/SDA2.
     */
    fun collectSupportedFiles(root: File, maxDepth: Int = 3, maxFiles: Int = 100): List<BrowserEntry> {
        val results = mutableListOf<BrowserEntry>()
        fun walk(dir: File, depth: Int) {
            if (depth > maxDepth || results.size >= maxFiles) return
            val children = dir.listFiles()?.sortedBy { it.name.lowercase() } ?: return
            for (child in children) {
                if (results.size >= maxFiles) break
                if (child.name.startsWith(".")) continue
                if (child.isDirectory) {
                    walk(child, depth + 1)
                } else {
                    val format = detectFormatFromName(child.name)
                    if (format != DocFormat.UNKNOWN) {
                        val relPath = child.absolutePath.removePrefix(root.absolutePath).trimStart('/')
                        val size = child.length()
                        results.add(
                            BrowserEntry(
                                file = child,
                                displayName = relPath.ifEmpty { child.name },
                                isDirectory = false,
                                format = format,
                                sizeBytes = size,
                                formattedMeta = "${formatFileSize(size)} · ${child.parent ?: ""}"
                            )
                        )
                    }
                }
            }
        }
        walk(root, 0)
        return results
    }

    fun detectFormatFromName(name: String): DocFormat {
        val lower = name.lowercase()
        return when {
            lower.endsWith(".pdf") -> DocFormat.PDF
            lower.endsWith(".pptx") -> DocFormat.PPTX
            lower.endsWith(".docx") -> DocFormat.DOCX
            lower.endsWith(".xlsx") -> DocFormat.XLSX
            lower.endsWith(".md") || lower.endsWith(".markdown") -> DocFormat.MARKDOWN
            lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".xhtml") -> DocFormat.HTML
            else -> DocFormat.UNKNOWN
        }
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.1f MB", mb)
    }
}
