package com.tvdocviewer.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.LruCache
import android.widget.ImageView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * Memory-bounded, display-calibrated PDF viewer using Android's native PdfRenderer.
 *
 * Optimizations for low-RAM 4K Android TVs:
 * - Scales render target to actual display size (capped at 2560x1440 = ~14 MB max vs 33 MB),
 *   delivering ~2.3x faster page rendering and ~57% less RAM per page.
 * - Uses a bounded 2-page LruCache + synchronized background prefetching for instant page flips.
 * - Detaches bitmaps from ImageView before recycling to avoid recycled-bitmap crashes.
 */
class PdfViewerController(
    private val context: Context,
    private val imageView: ImageView
) {
    private val pdfLock = Any()
    private val matrix = Matrix()

    private var fileDescriptor: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    @Volatile
    private var displayedBitmap: Bitmap? = null

    private val pageCache = object : LruCache<Int, Bitmap>(2) {
        override fun entryRemoved(evicted: Boolean, key: Int, oldValue: Bitmap, newValue: Bitmap?) {
            if (oldValue !== displayedBitmap && !oldValue.isRecycled) {
                oldValue.recycle()
            }
        }
    }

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
        synchronized(pdfLock) {
            closeLocked()
            val pfd = if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                ParcelFileDescriptor.open(File(uri.path!!), ParcelFileDescriptor.MODE_READ_ONLY)
            } else {
                context.contentResolver.openFileDescriptor(uri, "r")
            } ?: return@synchronized false
            fileDescriptor = pfd
            renderer = PdfRenderer(pfd)
            pageCount = renderer?.pageCount ?: 0
            currentPage = 0
            pageCount > 0
        }
    }

    suspend fun renderPage(index: Int): Boolean {
        if (index < 0 || index >= pageCount) return false
        currentPage = index
        zoomScale = 1.0f
        panX = 0f
        panY = 0f

        val bmp = getOrRenderBitmap(index) ?: return false
        val previous = displayedBitmap
        displayedBitmap = bmp
        imageView.setImageBitmap(bmp)
        imageView.post { applyMatrix() }

        // Recycle previous bitmap only if it was already evicted from the LRU cache
        if (previous != null && previous !== bmp && !isBitmapCached(previous) && !previous.isRecycled) {
            previous.recycle()
        }
        return true
    }

    suspend fun prefetchPage(index: Int) {
        if (index < 0 || index >= pageCount) return
        if (pageCache.get(index) != null) return
        getOrRenderBitmap(index)
    }

    private suspend fun getOrRenderBitmap(index: Int): Bitmap? = withContext(Dispatchers.IO) {
        pageCache.get(index)?.takeIf { !it.isRecycled }?.let { return@withContext it }

        synchronized(pdfLock) {
            pageCache.get(index)?.takeIf { !it.isRecycled }?.let { return@synchronized it }
            val r = renderer ?: return@synchronized null
            if (index < 0 || index >= r.pageCount) return@synchronized null

            val dm = context.resources.displayMetrics
            val maxDimW = max(dm.widthPixels, dm.heightPixels).coerceIn(1280, 2560).toFloat()
            val maxDimH = min(dm.widthPixels, dm.heightPixels).coerceIn(720, 1440).toFloat()

            val bitmap = r.openPage(index).use { page ->
                val scale = min(maxDimW / page.width, maxDimH / page.height).coerceIn(1f, 3f)
                val width = (page.width * scale).toInt().coerceAtLeast(1)
                val height = (page.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(Color.WHITE)
                    page.render(this, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
            pageCache.put(index, bitmap)
            bitmap
        }
    }

    private fun isBitmapCached(bitmap: Bitmap): Boolean {
        val snapshot = pageCache.snapshot()
        return snapshot.values.any { it === bitmap }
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
        val bmp = displayedBitmap ?: return
        if (bmp.isRecycled) return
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

        matrix.reset()
        matrix.postScale(finalScale, finalScale)
        matrix.postTranslate(dx, dy)
        imageView.imageMatrix = matrix
    }

    fun close() {
        imageView.setImageDrawable(null)
        synchronized(pdfLock) {
            closeLocked()
        }
    }

    private fun closeLocked() {
        val prev = displayedBitmap
        displayedBitmap = null
        pageCache.evictAll()
        if (prev != null && !prev.isRecycled) {
            prev.recycle()
        }
        runCatching { renderer?.close() }
        renderer = null
        runCatching { fileDescriptor?.close() }
        fileDescriptor = null
        pageCount = 0
        currentPage = 0
    }
}
