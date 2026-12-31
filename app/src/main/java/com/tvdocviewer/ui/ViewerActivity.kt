package com.tvdocviewer.ui

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import com.tvdocviewer.R
import com.tvdocviewer.data.RecentFilesStore
import com.tvdocviewer.databinding.ActivityViewerBinding
import com.tvdocviewer.model.DocFormat
import com.tvdocviewer.viewer.DocxSession
import com.tvdocviewer.viewer.PdfViewerController
import com.tvdocviewer.viewer.PptxSession
import com.tvdocviewer.viewer.XlsxSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

class ViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityViewerBinding
    private lateinit var recentStore: RecentFilesStore
    private lateinit var pdfController: PdfViewerController

    private val scope = CoroutineScope(Dispatchers.Main + Job())
    private var pdfPrefetchJob: Job? = null

    private var webView: WebView? = null
    private var currentFormat: DocFormat = DocFormat.UNKNOWN
    private var pptxSession: PptxSession? = null
    private var docxSession: DocxSession? = null
    private var xlsxSession: XlsxSession? = null
    private var pptxSlideCount: Int = 0
    private var pptxCurrentSlide: Int = 0
    private var pptxZoom: Float = 1.0f
    private var xlsxSheetCount: Int = 0
    private var xlsxCurrentSheet: Int = 0
    private var htmlTextZoom: Int = 100
    private var htmlDarkMode: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        recentStore = RecentFilesStore(this)
        pdfController = PdfViewerController(this, binding.pdfImageView)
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

        val explicitMime = intent?.type
        binding.progressBar.visibility = View.VISIBLE

        scope.launch {
            val (displayName, format) = withContext(Dispatchers.IO) {
                cleanupStaleTempPptx()
                val name = DocFormat.queryDisplayName(this@ViewerActivity, uri)
                val fmt = DocFormat.detect(this@ViewerActivity, uri, explicitMime)
                if (fmt != DocFormat.UNKNOWN) {
                    recentStore.addOrUpdate(uri.toString(), name, fmt)
                }
                name to fmt
            }

            currentFormat = format
            binding.tvHudTitle.text = displayName

            if (format == DocFormat.UNKNOWN) {
                showError(getString(R.string.error_unsupported))
                return@launch
            }
            loadDocument(uri, format)
        }
    }

    /**
     * Lazily instantiates WebView ONLY for Markdown, HTML, or PPTX so PDF viewing avoids
     * Chromium's ~60-120 MB RAM footprint and ~500 ms cold initialization cost.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(): WebView {
        webView?.let { return it }
        val wv = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isFocusable = true
            setBackgroundColor(getColor(R.color.tv_bg))
            settings.apply {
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
        }
        binding.webViewContainer.addView(wv)
        webView = wv
        return wv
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
            DocFormat.DOCX -> loadDocx(uri)
            DocFormat.XLSX -> loadXlsx(uri)
            DocFormat.UNKNOWN -> showError(getString(R.string.error_unsupported))
        }
    }

    private fun loadPdf(uri: Uri) {
        binding.pdfImageView.visibility = View.VISIBLE
        binding.webViewContainer.visibility = View.GONE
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
            prefetchPdfNeighbor(1)
        }
    }

    private fun prefetchPdfNeighbor(pageIndex: Int) {
        pdfPrefetchJob?.cancel()
        if (pageIndex !in 0 until pdfController.pageCount) return
        pdfPrefetchJob = scope.launch(Dispatchers.IO) {
            runCatching { pdfController.prefetchPage(pageIndex) }
        }
    }

    private fun openUriStream(uri: Uri): InputStream? {
        return if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
            FileInputStream(File(uri.path!!))
        } else {
            contentResolver.openInputStream(uri)
        }
    }

    @SuppressLint("JavascriptInterface")
    private fun loadMarkdown(uri: Uri) {
        binding.pdfImageView.visibility = View.GONE
        binding.webViewContainer.visibility = View.VISIBLE
        binding.btnHudPrev.visibility = View.VISIBLE
        binding.btnHudNext.visibility = View.VISIBLE
        val wv = ensureWebView()
        wv.settings.textZoom = 100

        scope.launch {
            val markdownText = withContext(Dispatchers.IO) {
                runCatching {
                    openUriStream(uri)?.use { it.bufferedReader().readText() }
                }.getOrNull()
            }
            binding.progressBar.visibility = View.GONE
            if (markdownText == null) {
                showError(getString(R.string.error_open_failed))
                return@launch
            }
            wv.removeJavascriptInterface("MarkdownBridge")
            wv.addJavascriptInterface(MarkdownJsBridge(markdownText), "MarkdownBridge")
            wv.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val scheme = request?.url?.scheme?.lowercase()
                    return scheme == "http" || scheme == "https"
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    wv.evaluateJavascript("window.initMarkdownFromBridge();", null)
                }
            }
            wv.loadUrl("file:///android_asset/markdown_viewer.html")
        }
    }

    private class MarkdownJsBridge(private val text: String) {
        @JavascriptInterface
        fun getText(): String = text
    }

    private fun loadHtml(uri: Uri) {
        binding.pdfImageView.visibility = View.GONE
        binding.webViewContainer.visibility = View.VISIBLE
        binding.btnHudPrev.visibility = View.VISIBLE
        binding.btnHudNext.visibility = View.VISIBLE
        binding.btnHudTheme.visibility = View.VISIBLE
        val wv = ensureWebView()
        wv.settings.domStorageEnabled = true
        wv.settings.loadWithOverviewMode = false
        wv.settings.textZoom = htmlTextZoom
        htmlDarkMode = false

        val localFile = if (uri.scheme == "file" && !uri.path.isNullOrBlank()) File(uri.path!!) else null
        val baseDir = localFile?.parentFile
        val baseHost = "local.tvdoc"

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url ?: return false
                val scheme = url.scheme?.lowercase()
                if (scheme == "http" || scheme == "https") {
                    return url.host != baseHost
                }
                return false
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url ?: return null
                if (url.host == baseHost && baseDir != null) {
                    val relPath = Uri.decode(url.path ?: "").trimStart('/')
                    if (relPath.isNotEmpty()) {
                        val target = File(baseDir, relPath)
                        val canonicalBase = runCatching { baseDir.canonicalPath }.getOrNull()
                        val canonicalTarget = runCatching { target.canonicalPath }.getOrNull()
                        if (canonicalBase != null && canonicalTarget != null &&
                            (canonicalTarget == canonicalBase || canonicalTarget.startsWith("$canonicalBase/")) &&
                            target.isFile
                        ) {
                            val mime = guessMimeType(target.name)
                            val encoding = if (mime.startsWith("text/") || mime.contains("javascript") ||
                                mime.contains("json") || mime.contains("xml")
                            ) "UTF-8" else null
                            return runCatching {
                                WebResourceResponse(mime, encoding, FileInputStream(target))
                            }.getOrNull()
                        }
                    }
                }
                val scheme = url.scheme?.lowercase()
                if (scheme == "http" || scheme == "https") {
                    return WebResourceResponse("text/plain", "UTF-8", "".byteInputStream())
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (htmlDarkMode) applyHtmlDarkMode(true)
            }
        }

        if (localFile != null && localFile.isFile) {
            binding.progressBar.visibility = View.GONE
            val encodedName = Uri.encode(localFile.name)
            wv.loadUrl("https://$baseHost/$encodedName")
            return
        }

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
            wv.loadDataWithBaseURL(
                "https://$baseHost/",
                html,
                "text/html",
                "UTF-8",
                null
            )
        }
    }

    private fun guessMimeType(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase()) {
            "html", "htm", "xhtml" -> "text/html"
            "css" -> "text/css"
            "js", "mjs" -> "application/javascript"
            "json" -> "application/json"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "ico" -> "image/x-icon"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "xml" -> "application/xml"
            "txt" -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    private fun applyHtmlDarkMode(enabled: Boolean) {
        val wv = webView ?: return
        val js = if (enabled) {
            """
            (function(){
              var id = '__tvdoc_dark_css';
              if (!document.getElementById(id)) {
                var s = document.createElement('style');
                s.id = id;
                s.textContent = 'html { filter: invert(0.92) hue-rotate(180deg) !important; background: #111 !important; } img, video, picture, svg { filter: invert(1) hue-rotate(180deg) !important; }';
                (document.head || document.documentElement).appendChild(s);
              }
            })();
            """.trimIndent()
        } else {
            "var el = document.getElementById('__tvdoc_dark_css'); if (el) el.remove();"
        }
        wv.evaluateJavascript(js, null)
    }

    @SuppressLint("JavascriptInterface")
    private fun loadPptx(uri: Uri) {
        binding.pdfImageView.visibility = View.GONE
        binding.webViewContainer.visibility = View.VISIBLE
        val wv = ensureWebView()
        wv.settings.textZoom = 100

        scope.launch {
            var parseError: String? = null
            val session = withContext(Dispatchers.IO) {
                runCatching {
                    val opened = if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                        PptxSession.openFile(File(uri.path!!))
                    } else {
                        openUriStream(uri)?.use { PptxSession.openStream(it, cacheDir) }
                    }
                    if (opened != null && opened.slideCount > 0) {
                        opened.getSlideJson(0)
                    }
                    opened
                }.onFailure { err ->
                    parseError = err.message ?: err.javaClass.simpleName
                }.getOrNull()
            }
            binding.progressBar.visibility = View.GONE
            if (session == null || session.slideCount == 0) {
                session?.close()
                val detail = parseError ?: "No slides found in PPTX"
                showError("${getString(R.string.error_open_failed)}\n($detail)")
                return@launch
            }
            pptxSession?.close()
            pptxSession = session
            pptxSlideCount = session.slideCount
            pptxCurrentSlide = 0
            pptxZoom = 1.0f

            wv.removeJavascriptInterface("PptxBridge")
            wv.addJavascriptInterface(PptxJsBridge(session), "PptxBridge")

            wv.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val scheme = request?.url?.scheme?.lowercase()
                    return scheme == "http" || scheme == "https"
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val url = request?.url ?: return null
                    if (url.host == PptxSession.PPTX_MEDIA_HOST) {
                        val relPath = Uri.decode(url.path ?: "").trimStart('/')
                        if (relPath == "__viewer.html") {
                            return runCatching {
                                WebResourceResponse("text/html", "UTF-8", assets.open("pptx_viewer.html"))
                            }.getOrNull()
                        }
                        val media = session.readMedia(relPath)
                        if (media != null) {
                            val headers = mapOf(
                                "Access-Control-Allow-Origin" to "*",
                                "Cache-Control" to "public, max-age=3600"
                            )
                            return WebResourceResponse(
                                media.first,
                                null,
                                200,
                                "OK",
                                headers,
                                ByteArrayInputStream(media.second)
                            )
                        }
                        return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), "".byteInputStream())
                    }
                    val scheme = url.scheme?.lowercase()
                    if (scheme == "http" || scheme == "https") {
                        return WebResourceResponse("text/plain", "UTF-8", "".byteInputStream())
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    wv.evaluateJavascript("window.initDeckFromBridge();", null)
                    prefetchPptxNeighbor(1)
                }
            }
            wv.loadUrl("https://${PptxSession.PPTX_MEDIA_HOST}/__viewer.html")
            updatePageIndicator(1, pptxSlideCount)
        }
    }

    private fun prefetchPptxNeighbor(index: Int) {
        val session = pptxSession ?: return
        if (index !in 0 until session.slideCount) return
        scope.launch(Dispatchers.IO) {
            runCatching { session.getSlideJson(index) }
        }
    }

    private class PptxJsBridge(private val session: PptxSession) {
        @JavascriptInterface
        fun getWidth(): Double = session.widthPx

        @JavascriptInterface
        fun getHeight(): Double = session.heightPx

        @JavascriptInterface
        fun getSlideCount(): Int = session.slideCount

        @JavascriptInterface
        fun getSlideJson(index: Int): String = session.getSlideJson(index)
    }

    private fun loadDocx(uri: Uri) {
        binding.pdfImageView.visibility = View.GONE
        binding.webViewContainer.visibility = View.VISIBLE
        binding.btnHudPrev.visibility = View.VISIBLE
        binding.btnHudNext.visibility = View.VISIBLE
        binding.btnHudTheme.visibility = View.VISIBLE
        val wv = ensureWebView()
        wv.settings.textZoom = 100

        scope.launch {
            var parseError: String? = null
            val session = withContext(Dispatchers.IO) {
                runCatching {
                    if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                        DocxSession.openFile(File(uri.path!!))
                    } else {
                        openUriStream(uri)?.use { DocxSession.openStream(it, cacheDir) }
                    }
                }.onFailure { err ->
                    parseError = err.message ?: err.javaClass.simpleName
                }.getOrNull()
            }
            binding.progressBar.visibility = View.GONE
            if (session == null) {
                val detail = parseError ?: "Invalid DOCX"
                showError("${getString(R.string.error_open_failed)}\n($detail)")
                return@launch
            }
            docxSession?.close()
            docxSession = session

            wv.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val scheme = request?.url?.scheme?.lowercase()
                    return scheme == "http" || scheme == "https"
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val url = request?.url ?: return null
                    if (url.host == DocxSession.DOCX_HOST) {
                        val relPath = Uri.decode(url.path ?: "").trimStart('/')
                        if (relPath == "__doc.html") {
                            return WebResourceResponse(
                                "text/html",
                                "UTF-8",
                                ByteArrayInputStream(session.renderedHtml.toByteArray(Charsets.UTF_8))
                            )
                        }
                        val media = session.readMedia(relPath)
                        if (media != null) {
                            return WebResourceResponse(
                                media.first,
                                null,
                                ByteArrayInputStream(media.second)
                            )
                        }
                        return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), "".byteInputStream())
                    }
                    val scheme = url.scheme?.lowercase()
                    if (scheme == "http" || scheme == "https") {
                        return WebResourceResponse("text/plain", "UTF-8", "".byteInputStream())
                    }
                    return super.shouldInterceptRequest(view, request)
                }
            }
            wv.loadUrl("https://${DocxSession.DOCX_HOST}/__doc.html")
        }
    }

    @SuppressLint("JavascriptInterface")
    private fun loadXlsx(uri: Uri) {
        binding.pdfImageView.visibility = View.GONE
        binding.webViewContainer.visibility = View.VISIBLE
        binding.btnHudPrev.visibility = View.VISIBLE
        binding.btnHudNext.visibility = View.VISIBLE
        binding.btnHudTheme.visibility = View.VISIBLE
        val wv = ensureWebView()
        wv.settings.textZoom = 100

        scope.launch {
            var parseError: String? = null
            val session = withContext(Dispatchers.IO) {
                runCatching {
                    val opened = if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                        XlsxSession.openFile(File(uri.path!!))
                    } else {
                        openUriStream(uri)?.use { XlsxSession.openStream(it, cacheDir) }
                    }
                    if (opened != null && opened.sheetCount > 0) {
                        opened.getSheetJson(0)
                    }
                    opened
                }.onFailure { err ->
                    parseError = err.message ?: err.javaClass.simpleName
                }.getOrNull()
            }
            binding.progressBar.visibility = View.GONE
            if (session == null || session.sheetCount == 0) {
                session?.close()
                val detail = parseError ?: "No sheets found in XLSX"
                showError("${getString(R.string.error_open_failed)}\n($detail)")
                return@launch
            }
            xlsxSession?.close()
            xlsxSession = session
            xlsxSheetCount = session.sheetCount
            xlsxCurrentSheet = 0

            wv.removeJavascriptInterface("XlsxBridge")
            wv.addJavascriptInterface(XlsxJsBridge(session), "XlsxBridge")
            wv.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val scheme = request?.url?.scheme?.lowercase()
                    return scheme == "http" || scheme == "https"
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    wv.evaluateJavascript("window.initWorkbookFromBridge();", null)
                    prefetchXlsxNeighbor(1)
                }
            }
            wv.loadUrl("file:///android_asset/xlsx_viewer.html")
            updateXlsxSheetIndicator()
        }
    }

    private fun prefetchXlsxNeighbor(index: Int) {
        val session = xlsxSession ?: return
        if (index !in 0 until session.sheetCount) return
        scope.launch(Dispatchers.IO) {
            runCatching { session.getSheetJson(index) }
        }
    }

    private fun updateXlsxSheetIndicator() {
        val session = xlsxSession ?: return
        val name = session.sheetNames.getOrNull(xlsxCurrentSheet) ?: "Sheet"
        val label = "$name (${xlsxCurrentSheet + 1} / $xlsxSheetCount)"
        binding.tvPageBadge.text = label
        binding.tvPageBadge.visibility = View.VISIBLE
        binding.tvHudStatus.text = label
    }

    private class XlsxJsBridge(private val session: XlsxSession) {
        @JavascriptInterface
        fun getSheetNamesJson(): String = session.getSheetNamesJson()

        @JavascriptInterface
        fun getSheetJson(index: Int): String = session.getSheetJson(index)
    }

    private fun navigatePrevious() {
        when (currentFormat) {
            DocFormat.PDF -> {
                if (pdfController.currentPage > 0) {
                    val target = pdfController.currentPage - 1
                    scope.launch {
                        pdfController.renderPage(target)
                        updatePageIndicator(pdfController.currentPage + 1, pdfController.pageCount)
                        prefetchPdfNeighbor(target - 1)
                    }
                }
            }
            DocFormat.PPTX -> {
                if (pptxCurrentSlide > 0) {
                    pptxCurrentSlide--
                    webView?.evaluateJavascript("window.goToSlide($pptxCurrentSlide);", null)
                    updatePageIndicator(pptxCurrentSlide + 1, pptxSlideCount)
                    prefetchPptxNeighbor(pptxCurrentSlide - 1)
                }
            }
            DocFormat.XLSX -> {
                if (xlsxCurrentSheet > 0) {
                    xlsxCurrentSheet--
                    webView?.evaluateJavascript("window.goToSheet($xlsxCurrentSheet);", null)
                    updateXlsxSheetIndicator()
                    prefetchXlsxNeighbor(xlsxCurrentSheet - 1)
                }
            }
            DocFormat.HTML, DocFormat.MARKDOWN, DocFormat.DOCX -> {
                webView?.evaluateJavascript(
                    "window.scrollBy({top: -Math.round(window.innerHeight * 0.85), behavior: 'smooth'});",
                    null
                )
            }
            else -> Unit
        }
    }

    private fun navigateNext() {
        when (currentFormat) {
            DocFormat.PDF -> {
                if (pdfController.currentPage + 1 < pdfController.pageCount) {
                    val target = pdfController.currentPage + 1
                    scope.launch {
                        pdfController.renderPage(target)
                        updatePageIndicator(pdfController.currentPage + 1, pdfController.pageCount)
                        prefetchPdfNeighbor(target + 1)
                    }
                }
            }
            DocFormat.PPTX -> {
                if (pptxCurrentSlide + 1 < pptxSlideCount) {
                    pptxCurrentSlide++
                    webView?.evaluateJavascript("window.goToSlide($pptxCurrentSlide);", null)
                    updatePageIndicator(pptxCurrentSlide + 1, pptxSlideCount)
                    prefetchPptxNeighbor(pptxCurrentSlide + 1)
                }
            }
            DocFormat.XLSX -> {
                if (xlsxCurrentSheet + 1 < xlsxSheetCount) {
                    xlsxCurrentSheet++
                    webView?.evaluateJavascript("window.goToSheet($xlsxCurrentSheet);", null)
                    updateXlsxSheetIndicator()
                    prefetchXlsxNeighbor(xlsxCurrentSheet + 1)
                }
            }
            DocFormat.HTML, DocFormat.MARKDOWN, DocFormat.DOCX -> {
                webView?.evaluateJavascript(
                    "window.scrollBy({top: Math.round(window.innerHeight * 0.85), behavior: 'smooth'});",
                    null
                )
            }
            else -> Unit
        }
    }

    private fun zoomIn() {
        when (currentFormat) {
            DocFormat.PDF -> pdfController.zoomIn()
            DocFormat.PPTX -> {
                pptxZoom = (pptxZoom + 0.2f).coerceAtMost(2.5f)
                webView?.evaluateJavascript("window.setZoom($pptxZoom);", null)
            }
            DocFormat.MARKDOWN, DocFormat.DOCX, DocFormat.XLSX -> {
                webView?.evaluateJavascript("window.adjustFontSize(2);", null)
            }
            DocFormat.HTML -> {
                htmlTextZoom = (htmlTextZoom + 15).coerceAtMost(250)
                webView?.settings?.textZoom = htmlTextZoom
            }
            DocFormat.UNKNOWN -> Unit
        }
    }

    private fun zoomOut() {
        when (currentFormat) {
            DocFormat.PDF -> pdfController.zoomOut()
            DocFormat.PPTX -> {
                pptxZoom = (pptxZoom - 0.2f).coerceAtLeast(0.6f)
                webView?.evaluateJavascript("window.setZoom($pptxZoom);", null)
            }
            DocFormat.MARKDOWN, DocFormat.DOCX, DocFormat.XLSX -> {
                webView?.evaluateJavascript("window.adjustFontSize(-2);", null)
            }
            DocFormat.HTML -> {
                htmlTextZoom = (htmlTextZoom - 15).coerceAtLeast(60)
                webView?.settings?.textZoom = htmlTextZoom
            }
            DocFormat.UNKNOWN -> Unit
        }
    }

    private fun resetZoom() {
        when (currentFormat) {
            DocFormat.PDF -> pdfController.fitToScreen()
            DocFormat.PPTX -> {
                pptxZoom = 1.0f
                webView?.evaluateJavascript("window.setZoom(1.0);", null)
            }
            DocFormat.MARKDOWN, DocFormat.DOCX, DocFormat.XLSX -> {
                webView?.evaluateJavascript("window.resetFontSize();", null)
            }
            DocFormat.HTML -> {
                htmlTextZoom = 100
                webView?.settings?.textZoom = htmlTextZoom
            }
            DocFormat.UNKNOWN -> Unit
        }
    }

    private fun toggleTheme() {
        when (currentFormat) {
            DocFormat.MARKDOWN, DocFormat.PPTX, DocFormat.DOCX, DocFormat.XLSX -> {
                webView?.evaluateJavascript("window.toggleTheme();", null)
            }
            DocFormat.HTML -> {
                htmlDarkMode = !htmlDarkMode
                applyHtmlDarkMode(htmlDarkMode)
            }
            else -> Unit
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

    private fun cleanupStaleTempPptx() {
        runCatching {
            cacheDir.listFiles()?.forEach { file ->
                if (file.name.startsWith("tvdoc_active_") && (
                        file.name.endsWith(".pptx") ||
                            file.name.endsWith(".docx") ||
                            file.name.endsWith(".xlsx")
                        )
                ) {
                    file.delete()
                }
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val hudVisible = binding.hudOverlay.visibility == View.VISIBLE

            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (hudVisible) {
                    binding.hudOverlay.visibility = View.GONE
                    return true
                }
                if (currentFormat == DocFormat.HTML && webView?.canGoBack() == true) {
                    webView?.goBack()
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
                        } else if (currentFormat == DocFormat.XLSX) {
                            webView?.evaluateJavascript("window.scrollHorizontalOrReturn(260);") { res ->
                                if (res == "false") navigateNext()
                            }
                        } else {
                            navigateNext()
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (currentFormat == DocFormat.PDF && pdfController.isZoomed) {
                            pdfController.pan(160f, 0f)
                        } else if (currentFormat == DocFormat.XLSX) {
                            webView?.evaluateJavascript("window.scrollHorizontalOrReturn(-260);") { res ->
                                if (res == "false") navigatePrevious()
                            }
                        } else {
                            navigatePrevious()
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (currentFormat == DocFormat.PDF && pdfController.isZoomed) {
                            pdfController.pan(0f, -160f)
                        } else if (currentFormat == DocFormat.MARKDOWN ||
                            currentFormat == DocFormat.HTML ||
                            currentFormat == DocFormat.DOCX ||
                            currentFormat == DocFormat.XLSX
                        ) {
                            webView?.evaluateJavascript("window.scrollBy({top: 280, behavior: 'smooth'});", null)
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (currentFormat == DocFormat.PDF && pdfController.isZoomed) {
                            pdfController.pan(0f, 160f)
                        } else if (currentFormat == DocFormat.MARKDOWN ||
                            currentFormat == DocFormat.HTML ||
                            currentFormat == DocFormat.DOCX ||
                            currentFormat == DocFormat.XLSX
                        ) {
                            webView?.evaluateJavascript("window.scrollBy({top: -280, behavior: 'smooth'});", null)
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
        pptxSession?.close()
        pptxSession = null
        docxSession?.close()
        docxSession = null
        xlsxSession?.close()
        xlsxSession = null
        webView?.let { wv ->
            wv.stopLoading()
            wv.removeJavascriptInterface("PptxBridge")
            wv.removeJavascriptInterface("MarkdownBridge")
            wv.removeJavascriptInterface("XlsxBridge")
            wv.webViewClient = WebViewClient()
            binding.webViewContainer.removeView(wv)
            wv.clearHistory()
            wv.loadUrl("about:blank")
            wv.destroy()
        }
        webView = null
    }

    companion object {
        const val EXTRA_FILE_PATH = "extra_file_path"
    }
}
