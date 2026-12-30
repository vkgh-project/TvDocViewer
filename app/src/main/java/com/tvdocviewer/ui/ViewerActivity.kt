package com.tvdocviewer.ui

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.KeyEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import com.tvdocviewer.R
import com.tvdocviewer.data.RecentFilesStore
import com.tvdocviewer.databinding.ActivityViewerBinding
import com.tvdocviewer.model.DocFormat
import com.tvdocviewer.viewer.PdfViewerController
import com.tvdocviewer.viewer.PptxDeck
import com.tvdocviewer.viewer.PptxParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

class ViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityViewerBinding
    private lateinit var recentStore: RecentFilesStore
    private lateinit var pdfController: PdfViewerController

    private val scope = CoroutineScope(Dispatchers.Main + Job())

    private var currentFormat: DocFormat = DocFormat.UNKNOWN
    private var pptxDeck: PptxDeck? = null
    private var pptxSlideCount: Int = 0
    private var pptxCurrentSlide: Int = 0
    private var pptxZoom: Float = 1.0f
    private var htmlTextZoom: Int = 100

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        recentStore = RecentFilesStore(this)
        pdfController = PdfViewerController(this, binding.pdfImageView)

        setupWebView()
        setupHudButtons()

        val filePath = intent?.getStringExtra(EXTRA_FILE_PATH)
        val uri = if (!filePath.isNullOrBlank()) {
            Uri.fromFile(File(filePath))
        } else {
            intent?.data
        }
        if (uri == null) {
            showError(getString(R.string.error_open_failed))
            return
        }

        val displayName = DocFormat.queryDisplayName(this, uri)
        currentFormat = DocFormat.detect(this, uri, intent?.type)
        binding.tvHudTitle.text = displayName

        if (currentFormat == DocFormat.UNKNOWN) {
            showError(getString(R.string.error_unsupported))
            return
        }

        recentStore.addOrUpdate(uri.toString(), displayName, currentFormat)
        loadDocument(uri, currentFormat)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        binding.docWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            builtInZoomControls = false
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = false
            textZoom = 100
        }
        binding.docWebView.setBackgroundColor(getColor(R.color.tv_bg))
        binding.docWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                // Keep 100% offline: block external http/https navigation
                val scheme = request?.url?.scheme?.lowercase()
                return scheme == "http" || scheme == "https"
            }
        }
    }

    private fun setupHudButtons() {
        binding.btnHudPrev.setOnClickListener { navigatePrevious() }
        binding.btnHudNext.setOnClickListener { navigateNext() }
        binding.btnHudZoomIn.setOnClickListener { zoomIn() }
        binding.btnHudZoomOut.setOnClickListener { zoomOut() }
        binding.btnHudFit.setOnClickListener { resetZoom() }
        binding.btnHudTheme.setOnClickListener { toggleTheme() }
    }

    private fun loadDocument(uri: Uri, format: DocFormat) {
        binding.progressBar.visibility = View.VISIBLE
        binding.tvError.visibility = View.GONE

        when (format) {
            DocFormat.PDF -> loadPdf(uri)
            DocFormat.MARKDOWN -> loadMarkdown(uri)
            DocFormat.HTML -> loadHtml(uri)
            DocFormat.PPTX -> loadPptx(uri)
            DocFormat.UNKNOWN -> showError(getString(R.string.error_unsupported))
        }
    }

    private fun loadPdf(uri: Uri) {
        binding.pdfImageView.visibility = View.VISIBLE
        binding.docWebView.visibility = View.GONE
        binding.btnHudTheme.visibility = View.GONE

        scope.launch {
            val opened = runCatching { pdfController.open(uri) }.getOrDefault(false)
            binding.progressBar.visibility = View.GONE
            if (!opened) {
                showError(getString(R.string.error_open_failed))
                return@launch
            }
            pdfController.renderPage(0)
            updatePageIndicator(1, pdfController.pageCount)
        }
    }

    private fun openUriStream(uri: Uri): InputStream? {
        return if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
            FileInputStream(File(uri.path!!))
        } else {
            contentResolver.openInputStream(uri)
        }
    }

    private fun loadMarkdown(uri: Uri) {
        binding.pdfImageView.visibility = View.GONE
        binding.docWebView.visibility = View.VISIBLE
        binding.btnHudPrev.visibility = View.GONE
        binding.btnHudNext.visibility = View.GONE
        binding.docWebView.settings.textZoom = 100

        scope.launch {
            val b64 = withContext(Dispatchers.IO) {
                runCatching {
                    openUriStream(uri)?.use { stream ->
                        Base64.encodeToString(stream.readBytes(), Base64.NO_WRAP)
                    }
                }.getOrNull()
            }
            binding.progressBar.visibility = View.GONE
            if (b64 == null) {
                showError(getString(R.string.error_open_failed))
                return@launch
            }
            binding.docWebView.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val scheme = request?.url?.scheme?.lowercase()
                    return scheme == "http" || scheme == "https"
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    binding.docWebView.evaluateJavascript("window.renderMarkdown('$b64');", null)
                }
            }
            binding.docWebView.loadUrl("file:///android_asset/markdown_viewer.html")
        }
    }

    private fun loadHtml(uri: Uri) {
        binding.pdfImageView.visibility = View.GONE
        binding.docWebView.visibility = View.VISIBLE
        binding.btnHudPrev.visibility = View.GONE
        binding.btnHudNext.visibility = View.GONE
        binding.btnHudTheme.visibility = View.GONE
        binding.docWebView.settings.loadWithOverviewMode = true
        binding.docWebView.settings.textZoom = htmlTextZoom

        scope.launch {
            val html = withContext(Dispatchers.IO) {
                runCatching {
                    openUriStream(uri)?.use { it.bufferedReader().readText() }
                }.getOrNull()
            }
            binding.progressBar.visibility = View.GONE
            if (html == null) {
                showError(getString(R.string.error_open_failed))
                return@launch
            }
            binding.docWebView.loadDataWithBaseURL(
                "https://local.invalid/",
                html,
                "text/html",
                "UTF-8",
                null
            )
        }
    }

    @SuppressLint("JavascriptInterface")
    private fun loadPptx(uri: Uri) {
        binding.pdfImageView.visibility = View.GONE
        binding.docWebView.visibility = View.VISIBLE
        binding.docWebView.settings.textZoom = 100

        scope.launch {
            var parseError: String? = null
            val deck = withContext(Dispatchers.IO) {
                runCatching {
                    if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                        PptxParser.parseFile(File(uri.path!!))
                    } else {
                        openUriStream(uri)?.use { PptxParser.parseStream(it) }
                    }
                }.onFailure { err ->
                    parseError = err.message ?: err.javaClass.simpleName
                }.getOrNull()
            }
            binding.progressBar.visibility = View.GONE
            if (deck == null || deck.slideCount == 0) {
                val detail = parseError ?: "No slides found in PPTX"
                showError("${getString(R.string.error_open_failed)}\n($detail)")
                return@launch
            }
            pptxDeck = deck
            pptxSlideCount = deck.slideCount
            pptxCurrentSlide = 0
            pptxZoom = 1.0f

            binding.docWebView.removeJavascriptInterface("PptxBridge")
            binding.docWebView.addJavascriptInterface(PptxJsBridge(deck), "PptxBridge")

            binding.docWebView.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val scheme = request?.url?.scheme?.lowercase()
                    return scheme == "http" || scheme == "https"
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    binding.docWebView.evaluateJavascript("window.initDeckFromBridge();", null)
                }
            }
            binding.docWebView.loadUrl("file:///android_asset/pptx_viewer.html")
            updatePageIndicator(1, pptxSlideCount)
        }
    }

    private class PptxJsBridge(private val deck: PptxDeck) {
        @JavascriptInterface
        fun getWidth(): Double = deck.widthPx

        @JavascriptInterface
        fun getHeight(): Double = deck.heightPx

        @JavascriptInterface
        fun getSlideCount(): Int = deck.slideCount

        @JavascriptInterface
        fun getSlideJson(index: Int): String {
            return deck.slidesJson.getOrNull(index).orEmpty()
        }
    }

    private fun navigatePrevious() {
        when (currentFormat) {
            DocFormat.PDF -> {
                if (pdfController.currentPage > 0) {
                    scope.launch {
                        pdfController.renderPage(pdfController.currentPage - 1)
                        updatePageIndicator(pdfController.currentPage + 1, pdfController.pageCount)
                    }
                }
            }
            DocFormat.PPTX -> {
                if (pptxCurrentSlide > 0) {
                    pptxCurrentSlide--
                    binding.docWebView.evaluateJavascript("window.goToSlide($pptxCurrentSlide);", null)
                    updatePageIndicator(pptxCurrentSlide + 1, pptxSlideCount)
                }
            }
            else -> Unit
        }
    }

    private fun navigateNext() {
        when (currentFormat) {
            DocFormat.PDF -> {
                if (pdfController.currentPage + 1 < pdfController.pageCount) {
                    scope.launch {
                        pdfController.renderPage(pdfController.currentPage + 1)
                        updatePageIndicator(pdfController.currentPage + 1, pdfController.pageCount)
                    }
                }
            }
            DocFormat.PPTX -> {
                if (pptxCurrentSlide + 1 < pptxSlideCount) {
                    pptxCurrentSlide++
                    binding.docWebView.evaluateJavascript("window.goToSlide($pptxCurrentSlide);", null)
                    updatePageIndicator(pptxCurrentSlide + 1, pptxSlideCount)
                }
            }
            else -> Unit
        }
    }

    private fun zoomIn() {
        when (currentFormat) {
            DocFormat.PDF -> pdfController.zoomIn()
            DocFormat.PPTX -> {
                pptxZoom = (pptxZoom + 0.2f).coerceAtMost(2.5f)
                binding.docWebView.evaluateJavascript("window.setZoom($pptxZoom);", null)
            }
            DocFormat.MARKDOWN -> binding.docWebView.evaluateJavascript("window.adjustFontSize(2);", null)
            DocFormat.HTML -> {
                htmlTextZoom = (htmlTextZoom + 15).coerceAtMost(250)
                binding.docWebView.settings.textZoom = htmlTextZoom
            }
            DocFormat.UNKNOWN -> Unit
        }
    }

    private fun zoomOut() {
        when (currentFormat) {
            DocFormat.PDF -> pdfController.zoomOut()
            DocFormat.PPTX -> {
                pptxZoom = (pptxZoom - 0.2f).coerceAtLeast(0.6f)
                binding.docWebView.evaluateJavascript("window.setZoom($pptxZoom);", null)
            }
            DocFormat.MARKDOWN -> binding.docWebView.evaluateJavascript("window.adjustFontSize(-2);", null)
            DocFormat.HTML -> {
                htmlTextZoom = (htmlTextZoom - 15).coerceAtLeast(60)
                binding.docWebView.settings.textZoom = htmlTextZoom
            }
            DocFormat.UNKNOWN -> Unit
        }
    }

    private fun resetZoom() {
        when (currentFormat) {
            DocFormat.PDF -> pdfController.fitToScreen()
            DocFormat.PPTX -> {
                pptxZoom = 1.0f
                binding.docWebView.evaluateJavascript("window.setZoom(1.0);", null)
            }
            DocFormat.MARKDOWN -> binding.docWebView.evaluateJavascript("window.resetFontSize();", null)
            DocFormat.HTML -> {
                htmlTextZoom = 100
                binding.docWebView.settings.textZoom = htmlTextZoom
            }
            DocFormat.UNKNOWN -> Unit
        }
    }

    private fun toggleTheme() {
        if (currentFormat == DocFormat.MARKDOWN || currentFormat == DocFormat.PPTX) {
            binding.docWebView.evaluateJavascript("window.toggleTheme();", null)
        }
    }

    private fun toggleHud() {
        val visible = binding.hudOverlay.visibility == View.VISIBLE
        binding.hudOverlay.visibility = if (visible) View.GONE else View.VISIBLE
        if (!visible) {
            val firstFocus = when {
                binding.btnHudNext.visibility == View.VISIBLE -> binding.btnHudNext
                else -> binding.btnHudZoomIn
            }
            firstFocus.requestFocus()
        }
    }

    private fun updatePageIndicator(current: Int, total: Int) {
        val label = "$current / $total"
        binding.tvPageBadge.text = label
        binding.tvPageBadge.visibility = View.VISIBLE
        binding.tvHudStatus.text = label
    }

    private fun showError(msg: String) {
        binding.progressBar.visibility = View.GONE
        binding.tvError.text = msg
        binding.tvError.visibility = View.VISIBLE
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val hudVisible = binding.hudOverlay.visibility == View.VISIBLE

            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (hudVisible) {
                    binding.hudOverlay.visibility = View.GONE
                    return true
                }
                finish()
                return true
            }

            if (event.keyCode == KeyEvent.KEYCODE_MENU) {
                toggleHud()
                return true
            }

            if (!hudVisible) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_SPACE -> {
                        toggleHud()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (currentFormat == DocFormat.PDF && pdfController.isZoomed) {
                            pdfController.pan(-160f, 0f)
                        } else {
                            navigateNext()
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (currentFormat == DocFormat.PDF && pdfController.isZoomed) {
                            pdfController.pan(160f, 0f)
                        } else {
                            navigatePrevious()
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (currentFormat == DocFormat.PDF && pdfController.isZoomed) {
                            pdfController.pan(0f, -160f)
                        } else if (currentFormat == DocFormat.MARKDOWN || currentFormat == DocFormat.HTML) {
                            binding.docWebView.evaluateJavascript("window.scrollBy({top: 280, behavior: 'smooth'});", null)
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (currentFormat == DocFormat.PDF && pdfController.isZoomed) {
                            pdfController.pan(0f, 160f)
                        } else if (currentFormat == DocFormat.MARKDOWN || currentFormat == DocFormat.HTML) {
                            binding.docWebView.evaluateJavascript("window.scrollBy({top: -280, behavior: 'smooth'});", null)
                        }
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        pdfController.close()
        binding.docWebView.destroy()
    }

    companion object {
        const val EXTRA_FILE_PATH = "extra_file_path"
    }
}
