package com.tvdocviewer.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.widget.ImageView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.min

class PdfViewerController(
    private val context: Context,
    private val imageView: ImageView
) {
    private var fileDescriptor: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private var currentBitmap: Bitmap? = null

    var pageCount: Int = 0
        private set
    var currentPage: Int = 0
        private set

    private var zoomScale: Float = 1.0f
    private var panX: Float = 0f
    private var panY: Float = 0f

    val isZoomed: Boolean
        get() = zoomScale > 1.05f

    suspend fun open(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        close()
        val pfd = if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
            ParcelFileDescriptor.open(File(uri.path!!), ParcelFileDescriptor.MODE_READ_ONLY)
        } else {
            context.contentResolver.openFileDescriptor(uri, "r")
        } ?: return@withContext false
        fileDescriptor = pfd
        renderer = PdfRenderer(pfd)
        pageCount = renderer?.pageCount ?: 0
        currentPage = 0
        pageCount > 0
    }

    suspend fun renderPage(index: Int): Boolean {
        val r = renderer ?: return false
        if (index < 0 || index >= pageCount) return false
        currentPage = index
        zoomScale = 1.0f
        panX = 0f
        panY = 0f

        val bmp = withContext(Dispatchers.IO) {
            r.openPage(index).use { page ->
                // Render crisp for 4K TV while keeping memory bounded (~32MB max)
                val maxWidth = 3840f
                val maxHeight = 2160f
                val scale = min(maxWidth / page.width, maxHeight / page.height).coerceIn(1f, 4f)
                val width = (page.width * scale).toInt().coerceAtLeast(1)
                val height = (page.height * scale).toInt().coerceAtLeast(1)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap
            }
        }

        currentBitmap?.recycle()
        currentBitmap = bmp
        imageView.setImageBitmap(bmp)
        imageView.post { applyMatrix() }
        return true
    }

    fun zoomIn() {
        zoomScale = (zoomScale + 0.35f).coerceAtMost(3.5f)
        applyMatrix()
    }

    fun zoomOut() {
        zoomScale = (zoomScale - 0.35f).coerceAtLeast(1.0f)
        if (zoomScale <= 1.01f) {
            panX = 0f
            panY = 0f
        }
        applyMatrix()
    }

    fun fitToScreen() {
        zoomScale = 1.0f
        panX = 0f
        panY = 0f
        applyMatrix()
    }

    fun pan(dx: Float, dy: Float) {
        if (!isZoomed) return
        panX += dx
        panY += dy
        applyMatrix()
    }

    fun applyMatrix() {
        val bmp = currentBitmap ?: return
        val viewW = imageView.width.toFloat()
        val viewH = imageView.height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return

        val fitScale = min(viewW / bmp.width, viewH / bmp.height)
        val finalScale = fitScale * zoomScale
        val scaledW = bmp.width * finalScale
        val scaledH = bmp.height * finalScale

        val maxPanX = ((scaledW - viewW) / 2f).coerceAtLeast(0f)
        val maxPanY = ((scaledH - viewH) / 2f).coerceAtLeast(0f)
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)

        val dx = (viewW - scaledW) / 2f + panX
        val dy = (viewH - scaledH) / 2f + panY

        val matrix = Matrix().apply {
            postScale(finalScale, finalScale)
            postTranslate(dx, dy)
        }
        imageView.imageMatrix = matrix
    }

    fun close() {
        currentBitmap?.recycle()
        currentBitmap = null
        runCatching { renderer?.close() }
        renderer = null
        runCatching { fileDescriptor?.close() }
        fileDescriptor = null
        pageCount = 0
        currentPage = 0
    }
}
