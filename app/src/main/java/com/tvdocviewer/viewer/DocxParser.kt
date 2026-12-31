package com.tvdocviewer.viewer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.max

/**
 * Lightweight 100% offline OOXML (.docx) session.
 *
 * Parses word/document.xml into clean, TV-readable HTML while serving embedded images
 * directly from ZipFile via `https://docx.local/<mediaPath>` (zero Base64, low RAM).
 */
class DocxSession private constructor(
    private val zipFile: ZipFile,
    private val tempFileToDelete: File?,
    private val entryIndex: Map<String, ZipEntry>,
    val renderedHtml: String
) : Closeable {

    private val zipLock = Any()

    fun readMedia(normalizedPath: String): Pair<String, ByteArray>? {
        val key = normalizedPath.trimStart('/').lowercase()
        val entry = entryIndex[key] ?: return null
        val bytes = synchronized(zipLock) {
            runCatching { zipFile.getInputStream(entry).use { it.readBytes() } }.getOrNull()
        } ?: return null

        val ext = key.substringAfterLast('.', "")
        val mime = when (ext) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "svg" -> "image/svg+xml"
            "bmp" -> "image/bmp"
            else -> "application/octet-stream"
        }
        if (bytes.size > LARGE_IMAGE_THRESHOLD_BYTES && (ext == "jpg" || ext == "jpeg" || ext == "png")) {
            downsampleLargeImage(bytes, isPng = ext == "png")?.let { return it }
        }
        return mime to bytes
    }

    private fun downsampleLargeImage(rawBytes: ByteArray, isPng: Boolean): Pair<String, ByteArray>? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            val maxSide = max(bounds.outWidth, bounds.outHeight)
            if (maxSide <= MAX_MEDIA_DIMENSION_PX) return null

            var sampleSize = 1
            while (maxSide / (sampleSize * 2) >= MAX_MEDIA_DIMENSION_PX) {
                sampleSize *= 2
            }
            val bmp = BitmapFactory.decodeByteArray(
                rawBytes,
                0,
                rawBytes.size,
                BitmapFactory.Options().apply { inSampleSize = sampleSize }
            ) ?: return null
            try {
                val out = ByteArrayOutputStream()
                if (isPng && bmp.hasAlpha()) {
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                    "image/png" to out.toByteArray()
                } else {
                    bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
                    "image/jpeg" to out.toByteArray()
                }
            } finally {
                bmp.recycle()
            }
        }.getOrNull()
    }

    override fun close() {
        synchronized(zipLock) {
            runCatching { zipFile.close() }
        }
        tempFileToDelete?.let { runCatching { it.delete() } }
    }

    companion object {
        const val DOCX_HOST = "docx.local"
        private const val LARGE_IMAGE_THRESHOLD_BYTES = 1_800_000
        private const val MAX_MEDIA_DIMENSION_PX = 1920

        fun openFile(file: File): DocxSession {
            val zf = ZipFile(file)
            return try {
                openZip(zf, tempFile = null)
            } catch (e: Exception) {
                runCatching { zf.close() }
                throw e
            }
        }

        fun openStream(inputStream: InputStream, cacheDir: File): DocxSession {
            val tmp = File(cacheDir, "tvdoc_active_${System.currentTimeMillis()}.docx")
            FileOutputStream(tmp).use { out -> inputStream.copyTo(out) }
            val zf = try {
                ZipFile(tmp)
            } catch (e: Exception) {
                runCatching { tmp.delete() }
                throw e
            }
            return try {
                openZip(zf, tempFile = tmp)
            } catch (e: Exception) {
                runCatching { zf.close() }
                runCatching { tmp.delete() }
                throw e
            }
        }

        private fun openZip(zipFile: ZipFile, tempFile: File?): DocxSession {
            val index = mutableMapOf<String, ZipEntry>()
            val entriesEnum = zipFile.entries()
            while (entriesEnum.hasMoreElements()) {
                val entry = entriesEnum.nextElement()
                if (!entry.isDirectory) {
                    index[entry.name.replace('\\', '/').trimStart('/').lowercase()] = entry
                }
            }

            val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            fun parseDoc(key: String): Document? {
                val entry = index[key] ?: return null
                val bytes = zipFile.getInputStream(entry).use { it.readBytes() }
                return runCatching { factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes)) }.getOrNull()
            }

            val rels = parseRels(parseDoc("word/_rels/document.xml.rels"))
            val styleHeadings = parseStyleHeadingLevels(parseDoc("word/styles.xml"))
            val docXml = parseDoc("word/document.xml")
                ?: throw IllegalStateException("Missing word/document.xml")

            val body = firstDescendant(docXml.documentElement, "body")
                ?: throw IllegalStateException("Empty DOCX document")

            val bodyHtml = StringBuilder(16_384)
            renderChildren(body, rels, index, styleHeadings, bodyHtml)

            return DocxSession(
                zipFile = zipFile,
                tempFileToDelete = tempFile,
                entryIndex = index,
                renderedHtml = wrapInHtmlShell(bodyHtml.toString())
            )
        }

        private fun renderChildren(
            parent: Element,
            rels: Map<String, String>,
            index: Map<String, ZipEntry>,
            styleHeadings: Map<String, Int>,
            out: StringBuilder
        ) {
            val kids = parent.childNodes
            for (i in 0 until kids.length) {
                val n = kids.item(i)
                if (n.nodeType != Node.ELEMENT_NODE) continue
                val el = n as Element
                when (localName(el)) {
                    "p" -> renderParagraph(el, rels, index, styleHeadings, out)
                    "tbl" -> renderTable(el, rels, index, styleHeadings, out)
                    "sdt" -> {
                        firstChild(el, "sdtContent")?.let { content ->
                            renderChildren(content, rels, index, styleHeadings, out)
                        }
                    }
                }
            }
        }

        private fun renderParagraph(
            pEl: Element,
            rels: Map<String, String>,
            index: Map<String, ZipEntry>,
            styleHeadings: Map<String, Int>,
            out: StringBuilder
        ) {
            val pPr = firstChild(pEl, "pPr")
            val styleId = pPr?.let { firstChild(it, "pStyle") }?.let { attrVal(it, "val") }.orEmpty()

            val headingLevel = detectHeadingLevel(styleId, styleHeadings)
            val alignAttr = pPr?.let { firstChild(it, "jc") }?.let { attrVal(it, "val") }
            val alignCss = when (alignAttr) {
                "center" -> "center"
                "right", "end" -> "right"
                "both", "distribute" -> "justify"
                else -> null
            }

            val numPr = pPr?.let { firstChild(it, "numPr") }
            val isList = numPr != null
            val listLvl = numPr?.let { firstChild(it, "ilvl") }?.let { attrVal(it, "val")?.toIntOrNull() } ?: 0

            val inner = StringBuilder()
            if (isList) {
                inner.append("<span class=\"bullet\">• </span>")
            }

            val kids = pEl.childNodes
            for (i in 0 until kids.length) {
                val n = kids.item(i)
                if (n.nodeType != Node.ELEMENT_NODE) continue
                val el = n as Element
                when (localName(el)) {
                    "r" -> renderRun(el, rels, index, inner)
                    "hyperlink" -> {
                        val sub = StringBuilder()
                        val hk = el.childNodes
                        for (j in 0 until hk.length) {
                            val hn = hk.item(j)
                            if (hn.nodeType == Node.ELEMENT_NODE && localName(hn as Element) == "r") {
                                renderRun(hn, rels, index, sub)
                            }
                        }
                        if (sub.isNotEmpty()) {
                            inner.append("<span class=\"link\">").append(sub).append("</span>")
                        }
                    }
                    "sdt" -> {
                        firstChild(el, "sdtContent")?.let { content ->
                            val ck = content.childNodes
                            for (j in 0 until ck.length) {
                                val cn = ck.item(j)
                                if (cn.nodeType == Node.ELEMENT_NODE && localName(cn as Element) == "r") {
                                    renderRun(cn, rels, index, inner)
                                }
                            }
                        }
                    }
                }
            }

            if (inner.isEmpty()) {
                out.append("<div class=\"spacer\"></div>")
                return
            }

            val tag = when (headingLevel) {
                1 -> "h1"
                2 -> "h2"
                3 -> "h3"
                4 -> "h4"
                else -> "p"
            }
            val styles = mutableListOf<String>()
            if (alignCss != null) styles.add("text-align:$alignCss")
            if (isList) styles.add("padding-left:${(listLvl + 1) * 20}px")
            val styleAttr = if (styles.isNotEmpty()) " style=\"${styles.joinToString(";")}\"" else ""

            out.append("<").append(tag).append(styleAttr).append(">")
                .append(inner)
                .append("</").append(tag).append(">")
        }

        private fun renderRun(
            rEl: Element,
            rels: Map<String, String>,
            index: Map<String, ZipEntry>,
            out: StringBuilder
        ) {
            val rPr = firstChild(rEl, "rPr")
            val bold = rPr != null && isToggleOn(firstChild(rPr, "b"))
            val italic = rPr != null && isToggleOn(firstChild(rPr, "i"))
            val underline = rPr?.let { firstChild(it, "u") }?.let {
                val v = attrVal(it, "val")
                v == null || v != "none"
            } ?: false
            val strike = rPr != null && isToggleOn(firstChild(rPr, "strike"))
            val szHalfPt = rPr?.let { firstChild(it, "sz") }?.let { attrVal(it, "val")?.toDoubleOrNull() }
            val colorHex = rPr?.let { firstChild(it, "color") }?.let { attrVal(it, "val") }
                ?.takeIf { it.length == 6 && !it.equals("auto", ignoreCase = true) }

            val styles = mutableListOf<String>()
            if (bold) styles.add("font-weight:700")
            if (italic) styles.add("font-style:italic")
            if (underline && strike) {
                styles.add("text-decoration:underline line-through")
            } else if (underline) {
                styles.add("text-decoration:underline")
            } else if (strike) {
                styles.add("text-decoration:line-through")
            }
            if (szHalfPt != null && szHalfPt > 0) {
                val pt = (szHalfPt / 2.0).coerceIn(8.0, 44.0)
                styles.add("font-size:${(pt * 1.15).toInt()}px")
            }
            if (colorHex != null) {
                // Skip pure black on dark theme so text stays readable; apply accent colors
                if (!colorHex.equals("000000", ignoreCase = true) && !colorHex.equals("111111", ignoreCase = true)) {
                    styles.add("color:#$colorHex")
                }
            }

            val kids = rEl.childNodes
            for (i in 0 until kids.length) {
                val n = kids.item(i)
                if (n.nodeType != Node.ELEMENT_NODE) continue
                val el = n as Element
                when (localName(el)) {
                    "t", "delText" -> {
                        val txt = el.textContent.orEmpty()
                        if (txt.isNotEmpty()) {
                            if (styles.isNotEmpty()) {
                                out.append("<span style=\"").append(styles.joinToString(";")).append("\">")
                                    .append(escapeHtml(txt))
                                    .append("</span>")
                            } else {
                                out.append(escapeHtml(txt))
                            }
                        }
                    }
                    "br" -> out.append("<br>")
                    "tab" -> out.append("&emsp;")
                    "drawing", "pict" -> {
                        val blip = firstDescendant(el, "blip")
                        val embedId = blip?.let { findRelAttr(it, "embed") }
                            ?: firstDescendant(el, "imagedata")?.let { findRelAttr(it, "id") }
                        val target = embedId?.let { rels[it] }
                        if (target != null) {
                            val mediaPath = normalizeWordPath("word/", target).lowercase()
                            if (index.containsKey(mediaPath)) {
                                out.append("<div class=\"img-wrap\"><img src=\"https://")
                                    .append(DOCX_HOST).append("/").append(mediaPath)
                                    .append("\" loading=\"lazy\"></div>")
                            }
                        }
                    }
                }
            }
        }

        private fun renderTable(
            tblEl: Element,
            rels: Map<String, String>,
            index: Map<String, ZipEntry>,
            styleHeadings: Map<String, Int>,
            out: StringBuilder
        ) {
            out.append("<div class=\"tbl-wrap\"><table>")
            val kids = tblEl.childNodes
            for (i in 0 until kids.length) {
                val n = kids.item(i)
                if (n.nodeType != Node.ELEMENT_NODE || localName(n as Element) != "tr") continue
                out.append("<tr>")
                val cells = n.childNodes
                for (j in 0 until cells.length) {
                    val cn = cells.item(j)
                    if (cn.nodeType != Node.ELEMENT_NODE || localName(cn as Element) != "tc") continue
                    val tc = cn as Element
                    val tcPr = firstChild(tc, "tcPr")
                    val colSpan = tcPr?.let { firstChild(it, "gridSpan") }
                        ?.let { attrVal(it, "val")?.toIntOrNull() } ?: 1
                    val shdFill = tcPr?.let { firstChild(it, "shd") }?.let { attrVal(it, "fill") }
                        ?.takeIf { it.length == 6 && !it.equals("auto", ignoreCase = true) && !it.equals("FFFFFF", ignoreCase = true) }

                    out.append("<td")
                    if (colSpan > 1) out.append(" colspan=\"").append(colSpan).append("\"")
                    if (shdFill != null) out.append(" style=\"background:#").append(shdFill).append(";color:#0f172a\"")
                    out.append(">")
                    renderChildren(tc, rels, index, styleHeadings, out)
                    out.append("</td>")
                }
                out.append("</tr>")
            }
            out.append("</table></div>")
        }

        private fun detectHeadingLevel(styleId: String, styleHeadings: Map<String, Int>): Int {
            if (styleId.isEmpty()) return 0
            styleHeadings[styleId.lowercase()]?.let { return it }
            val lower = styleId.lowercase()
            return when {
                lower == "title" || lower == "heading1" || lower == "1" -> 1
                lower == "subtitle" || lower == "heading2" || lower == "2" -> 2
                lower == "heading3" || lower == "3" -> 3
                lower == "heading4" || lower == "4" -> 4
                else -> 0
            }
        }

        private fun parseStyleHeadingLevels(doc: Document?): Map<String, Int> {
            if (doc == null) return emptyMap()
            val map = mutableMapOf<String, Int>()
            val kids = doc.documentElement.childNodes
            for (i in 0 until kids.length) {
                val n = kids.item(i)
                if (n.nodeType != Node.ELEMENT_NODE || localName(n as Element) != "style") continue
                val id = attrVal(n, "styleId")?.lowercase() ?: continue
                val name = firstChild(n, "name")?.let { attrVal(it, "val") }?.lowercase().orEmpty()
                val lvl = when {
                    name == "title" || name == "heading 1" -> 1
                    name == "subtitle" || name == "heading 2" -> 2
                    name == "heading 3" -> 3
                    name == "heading 4" -> 4
                    else -> 0
                }
                if (lvl > 0) map[id] = lvl
            }
            return map
        }

        private fun parseRels(doc: Document?): Map<String, String> {
            if (doc == null) return emptyMap()
            val map = mutableMapOf<String, String>()
            val kids = doc.documentElement.childNodes
            for (i in 0 until kids.length) {
                val n = kids.item(i)
                if (n.nodeType != Node.ELEMENT_NODE || localName(n as Element) != "Relationship") continue
                val id = n.getAttribute("Id")
                val target = n.getAttribute("Target")
                if (id.isNotBlank() && target.isNotBlank()) map[id] = target
            }
            return map
        }

        private fun isToggleOn(el: Element?): Boolean {
            if (el == null) return false
            val v = attrVal(el, "val") ?: return true
            return v != "0" && !v.equals("false", ignoreCase = true)
        }

        private fun attrVal(el: Element, localAttr: String): String? {
            val attrs = el.attributes
            for (i in 0 until attrs.length) {
                val a = attrs.item(i)
                val name = a.localName ?: a.nodeName.substringAfter(':')
                if (name == localAttr) return a.nodeValue
            }
            return null
        }

        private fun findRelAttr(el: Element, localAttr: String): String? {
            val attrs = el.attributes
            var fallback: String? = null
            for (i in 0 until attrs.length) {
                val a = attrs.item(i)
                val name = a.localName ?: a.nodeName.substringAfter(':')
                if (name == localAttr) {
                    if (a.namespaceURI.orEmpty().contains("relationships") || a.nodeName.contains(':')) {
                        return a.nodeValue
                    }
                    fallback = a.nodeValue
                }
            }
            return fallback
        }

        private fun normalizeWordPath(baseDir: String, target: String): String {
            val cleaned = target.replace('\\', '/')
            val combined = if (cleaned.startsWith("/")) cleaned.removePrefix("/") else baseDir + cleaned
            val parts = mutableListOf<String>()
            for (seg in combined.split("/")) {
                when (seg) {
                    "", "." -> Unit
                    ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                    else -> parts.add(seg)
                }
            }
            return parts.joinToString("/")
        }

        private fun localName(el: Element): String = el.localName ?: el.tagName.substringAfter(':')

        private fun firstChild(parent: Element, name: String): Element? {
            val nodes = parent.childNodes
            for (i in 0 until nodes.length) {
                val n = nodes.item(i)
                if (n.nodeType == Node.ELEMENT_NODE && localName(n as Element) == name) return n
            }
            return null
        }

        private fun firstDescendant(parent: Element, name: String): Element? {
            val nodes = parent.childNodes
            for (i in 0 until nodes.length) {
                val n = nodes.item(i)
                if (n.nodeType != Node.ELEMENT_NODE) continue
                val el = n as Element
                if (localName(el) == name) return el
                firstDescendant(el, name)?.let { return it }
            }
            return null
        }

        private fun escapeHtml(s: String): String {
            val sb = StringBuilder(s.length)
            for (ch in s) {
                when (ch) {
                    '&' -> sb.append("&amp;")
                    '<' -> sb.append("&lt;")
                    '>' -> sb.append("&gt;")
                    '"' -> sb.append("&quot;")
                    else -> sb.append(ch)
                }
            }
            return sb.toString()
        }

        private fun wrapInHtmlShell(bodyHtml: String): String = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<style>
  :root {
    --bg: #0f172a;
    --paper: #162033;
    --fg: #f1f5f9;
    --muted: #94a3b8;
    --border: #334155;
    --accent: #38bdf8;
    --font-size: 16px;
  }
  body.light {
    --bg: #e2e8f0;
    --paper: #ffffff;
    --fg: #0f172a;
    --muted: #475569;
    --border: #cbd5e1;
    --accent: #0284c7;
  }
  * { box-sizing: border-box; }
  html, body {
    margin: 0;
    padding: 0;
    background: var(--bg);
    color: var(--fg);
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    font-size: var(--font-size);
    line-height: 1.55;
    -webkit-text-size-adjust: none;
  }
  #doc {
    max-width: 880px;
    margin: 24px auto 80px;
    padding: 36px 48px;
    background: var(--paper);
    border-radius: 10px;
    box-shadow: 0 12px 32px rgba(0,0,0,0.35);
  }
  h1, h2, h3, h4 { color: var(--fg); margin: 1.1em 0 0.45em; line-height: 1.25; }
  h1 { font-size: 1.65em; border-bottom: 1px solid var(--border); padding-bottom: 0.25em; }
  h2 { font-size: 1.35em; }
  h3 { font-size: 1.15em; }
  p { margin: 0.45em 0; }
  .spacer { height: 0.6em; }
  .bullet { color: var(--accent); font-weight: 700; }
  .link { color: var(--accent); text-decoration: underline; }
  .img-wrap { margin: 14px 0; text-align: center; }
  .img-wrap img { max-width: 100%; height: auto; border-radius: 6px; }
  .tbl-wrap { overflow-x: auto; margin: 14px 0; }
  table { width: 100%; border-collapse: collapse; font-size: 0.92em; }
  td { border: 1px solid var(--border); padding: 7px 10px; vertical-align: top; }
  td p { margin: 0.15em 0; }
</style>
</head>
<body>
<div id="doc">$bodyHtml</div>
<script>
(function(){
  let fontSize = 16;
  window.toggleTheme = function() { document.body.classList.toggle("light"); };
  window.adjustFontSize = function(delta) {
    fontSize = Math.max(10, Math.min(32, fontSize + delta));
    document.documentElement.style.setProperty("--font-size", fontSize + "px");
  };
  window.resetFontSize = function() {
    fontSize = 16;
    document.documentElement.style.setProperty("--font-size", fontSize + "px");
  };
})();
</script>
</body>
</html>
        """.trimIndent()
    }
}
