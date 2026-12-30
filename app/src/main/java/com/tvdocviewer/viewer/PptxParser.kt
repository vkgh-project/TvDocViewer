package com.tvdocviewer.viewer

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

data class PptxDeck(
    val widthPx: Double,
    val heightPx: Double,
    val slidesJson: List<String>
) {
    val slideCount: Int get() = slidesJson.size
}

/**
 * Lightweight 100% offline OOXML (.pptx) parser using Android's built-in ZipFile/ZipInputStream
 * and XmlPullParser. Extracts slide order, dimensions, background color, positioned text frames,
 * tables, and embedded images into per-slide JSON strings.
 */
object PptxParser {

    // 1 point = 12700 EMUs; 1 CSS px (at 96 DPI) = 9525 EMUs
    private const val EMU_PER_PX = 9525.0

    fun parseFile(file: File): PptxDeck {
        val entries = mutableMapOf<String, ByteArray>()
        ZipFile(file).use { zf ->
            val enumEntries = zf.entries()
            while (enumEntries.hasMoreElements()) {
                val entry = enumEntries.nextElement()
                if (!entry.isDirectory && shouldKeepEntry(entry.name)) {
                    val norm = normalizeZipKey(entry.name)
                    zf.getInputStream(entry).use { stream ->
                        entries[norm] = stream.readBytes()
                    }
                }
            }
        }
        return parseEntries(entries)
    }

    fun parseStream(inputStream: InputStream): PptxDeck {
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(inputStream).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && shouldKeepEntry(entry.name)) {
                    val norm = normalizeZipKey(entry.name)
                    entries[norm] = zis.readBytes()
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return parseEntries(entries)
    }

    private fun shouldKeepEntry(rawName: String): Boolean {
        val lower = normalizeZipKey(rawName)
        return lower == "ppt/presentation.xml" ||
            lower == "ppt/_rels/presentation.xml.rels" ||
            (lower.startsWith("ppt/slides/") && (lower.endsWith(".xml") || lower.endsWith(".rels"))) ||
            lower.startsWith("ppt/media/")
    }

    private fun normalizeZipKey(rawName: String): String {
        return rawName.replace('\\', '/').trimStart('/').lowercase()
    }

    private fun parseEntries(entries: Map<String, ByteArray>): PptxDeck {
        // Default 16:9 slide size (960x540 px)
        var slideWidthPx = 960.0
        var slideHeightPx = 540.0
        val slideRelIds = mutableListOf<String>()

        entries["ppt/presentation.xml"]?.let { bytes ->
            val parser = newXmlParser(bytes)
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    when (parser.name) {
                        "sldSz" -> {
                            val cx = parser.getAttributeValue(null, "cx")?.toDoubleOrNull()
                            val cy = parser.getAttributeValue(null, "cy")?.toDoubleOrNull()
                            if (cx != null && cy != null && cx > 0 && cy > 0) {
                                slideWidthPx = cx / EMU_PER_PX
                                slideHeightPx = cy / EMU_PER_PX
                            }
                        }
                        "sldId" -> {
                            // <p:sldId id="256" r:id="rId2"/> has BOTH id and r:id!
                            val rId = findRelationshipAttr(parser, "id")
                            if (!rId.isNullOrBlank()) slideRelIds.add(rId)
                        }
                    }
                }
                event = parser.next()
            }
        }

        val presRels = parseRelationships(entries["ppt/_rels/presentation.xml.rels"])
        val resolvedFromRels = slideRelIds.mapNotNull { rId ->
            presRels[rId]?.let { target -> normalizePptPath("ppt/", target).lowercase() }
        }.filter { entries.containsKey(it) }

        val slidePaths = if (resolvedFromRels.isNotEmpty()) {
            resolvedFromRels
        } else {
            entries.keys
                .filter { it.startsWith("ppt/slides/slide") && it.endsWith(".xml") }
                .sortedBy {
                    it.removePrefix("ppt/slides/slide")
                        .removeSuffix(".xml")
                        .toIntOrNull() ?: 9999
                }
        }

        val slidesList = mutableListOf<String>()
        for (slidePath in slidePaths) {
            val slideBytes = entries[slidePath] ?: continue
            val slideFileName = slidePath.substringAfterLast('/')
            val relsPath = "ppt/slides/_rels/$slideFileName.rels"
            val slideRels = parseRelationships(entries[relsPath])
            slidesList.add(parseSlide(slideBytes, slideRels, entries).toString())
        }

        return PptxDeck(
            widthPx = slideWidthPx,
            heightPx = slideHeightPx,
            slidesJson = slidesList
        )
    }

    private fun parseSlide(
        slideBytes: ByteArray,
        slideRels: Map<String, String>,
        entries: Map<String, ByteArray>
    ): JSONObject {
        val elements = JSONArray()
        var bgColor: String? = null
        val parser = newXmlParser(slideBytes)
        var event = parser.eventType

        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "bg" -> bgColor = parseBackgroundColor(parser)
                    "sp" -> parseShape(parser)?.let { elements.put(it) }
                    "pic" -> parsePicture(parser, slideRels, entries)?.let { elements.put(it) }
                    "graphicFrame" -> parseTableFrame(parser)?.let { elements.put(it) }
                }
            }
            event = parser.next()
        }

        return JSONObject().apply {
            if (!bgColor.isNullOrBlank()) put("bg", bgColor)
            put("elements", elements)
        }
    }

    private fun parseBackgroundColor(parser: XmlPullParser): String? {
        var color: String? = null
        var depth = 1
        while (depth > 0) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> {
                    depth++
                    if (parser.name == "srgbClr" && color == null) {
                        color = parser.getAttributeValue(null, "val")
                    }
                }
                XmlPullParser.END_TAG -> depth--
            }
        }
        return color
    }

    private fun parseShape(parser: XmlPullParser): JSONObject? {
        var x = 40.0
        var y = 40.0
        var w = 880.0
        var h = 200.0
        val paragraphs = JSONArray()

        var inParagraph = false
        var currentRuns = JSONArray()
        var currentAlign: String? = null
        var currentBullet = false

        var inRun = false
        var runBold = false
        var runItalic = false
        var runSizePt: Double? = null
        var runColor: String? = null
        var inRPr = false

        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    depth++
                    when (parser.name) {
                        "off" -> {
                            parser.getAttributeValue(null, "x")?.toDoubleOrNull()?.let { x = it / EMU_PER_PX }
                            parser.getAttributeValue(null, "y")?.toDoubleOrNull()?.let { y = it / EMU_PER_PX }
                        }
                        "ext" -> {
                            parser.getAttributeValue(null, "cx")?.toDoubleOrNull()?.let { w = it / EMU_PER_PX }
                            parser.getAttributeValue(null, "cy")?.toDoubleOrNull()?.let { h = it / EMU_PER_PX }
                        }
                        "p" -> {
                            inParagraph = true
                            currentRuns = JSONArray()
                            currentAlign = null
                            currentBullet = false
                        }
                        "pPr" -> if (inParagraph) {
                            currentAlign = when (parser.getAttributeValue(null, "algn")) {
                                "ctr" -> "center"
                                "r" -> "right"
                                "just" -> "justify"
                                else -> null
                            }
                        }
                        "buChar", "buAutoNum" -> if (inParagraph) currentBullet = true
                        "buNone" -> if (inParagraph) currentBullet = false
                        "r", "fld" -> if (inParagraph) {
                            inRun = true
                            runBold = false
                            runItalic = false
                            runSizePt = null
                            runColor = null
                        }
                        "rPr" -> if (inRun) {
                            inRPr = true
                            runBold = parser.getAttributeValue(null, "b") == "1"
                            runItalic = parser.getAttributeValue(null, "i") == "1"
                            parser.getAttributeValue(null, "sz")?.toDoubleOrNull()?.let {
                                runSizePt = it / 100.0
                            }
                        }
                        "srgbClr" -> if (inRPr) {
                            runColor = parser.getAttributeValue(null, "val")
                        }
                        "t" -> if (inRun) {
                            val text = parser.nextText()
                            depth-- // nextText consumes END_TAG
                            if (text.isNotEmpty()) {
                                currentRuns.put(
                                    JSONObject().apply {
                                        put("text", text)
                                        if (runBold) put("bold", true)
                                        if (runItalic) put("italic", true)
                                        if (runSizePt != null) put("sizePt", runSizePt)
                                        if (runColor != null) put("color", runColor)
                                    }
                                )
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "rPr" -> inRPr = false
                        "r", "fld" -> inRun = false
                        "p" -> {
                            if (currentRuns.length() > 0) {
                                paragraphs.put(
                                    JSONObject().apply {
                                        put("runs", currentRuns)
                                        if (currentAlign != null) put("align", currentAlign)
                                        if (currentBullet) put("bullet", true)
                                    }
                                )
                            }
                            inParagraph = false
                        }
                    }
                    depth--
                }
            }
        }

        if (paragraphs.length() == 0) return null
        return JSONObject().apply {
            put("type", "text")
            put("x", x)
            put("y", y)
            put("w", w)
            put("h", h)
            put("paragraphs", paragraphs)
        }
    }

    private fun parsePicture(
        parser: XmlPullParser,
        slideRels: Map<String, String>,
        entries: Map<String, ByteArray>
    ): JSONObject? {
        var x = 0.0
        var y = 0.0
        var w = 400.0
        var h = 300.0
        var embedId: String? = null

        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    depth++
                    when (parser.name) {
                        "blip" -> embedId = findRelationshipAttr(parser, "embed")
                        "off" -> {
                            parser.getAttributeValue(null, "x")?.toDoubleOrNull()?.let { x = it / EMU_PER_PX }
                            parser.getAttributeValue(null, "y")?.toDoubleOrNull()?.let { y = it / EMU_PER_PX }
                        }
                        "ext" -> {
                            parser.getAttributeValue(null, "cx")?.toDoubleOrNull()?.let { w = it / EMU_PER_PX }
                            parser.getAttributeValue(null, "cy")?.toDoubleOrNull()?.let { h = it / EMU_PER_PX }
                        }
                    }
                }
                XmlPullParser.END_TAG -> depth--
            }
        }

        val target = embedId?.let { slideRels[it] } ?: return null
        val mediaPath = normalizePptPath("ppt/slides/", target).lowercase()
        val mediaBytes = entries[mediaPath] ?: return null
        val mime = when (mediaPath.substringAfterLast('.')) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "svg" -> "image/svg+xml"
            else -> "image/png"
        }
        val dataUri = "data:$mime;base64," + Base64.encodeToString(mediaBytes, Base64.NO_WRAP)
        return JSONObject().apply {
            put("type", "image")
            put("x", x)
            put("y", y)
            put("w", w)
            put("h", h)
            put("src", dataUri)
        }
    }

    private fun parseTableFrame(parser: XmlPullParser): JSONObject? {
        var x = 40.0
        var y = 80.0
        var w = 880.0
        val rows = JSONArray()
        var currentRow: JSONArray? = null
        var currentCellText: StringBuilder? = null

        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    depth++
                    when (parser.name) {
                        "off" -> {
                            parser.getAttributeValue(null, "x")?.toDoubleOrNull()?.let { x = it / EMU_PER_PX }
                            parser.getAttributeValue(null, "y")?.toDoubleOrNull()?.let { y = it / EMU_PER_PX }
                        }
                        "ext" -> {
                            parser.getAttributeValue(null, "cx")?.toDoubleOrNull()?.let { w = it / EMU_PER_PX }
                        }
                        "tr" -> currentRow = JSONArray()
                        "tc" -> currentCellText = StringBuilder()
                        "t" -> if (currentCellText != null) {
                            currentCellText.append(parser.nextText())
                            depth--
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "tc" -> {
                            currentRow?.put(currentCellText?.toString()?.trim().orEmpty())
                            currentCellText = null
                        }
                        "tr" -> {
                            currentRow?.let { rows.put(it) }
                            currentRow = null
                        }
                    }
                    depth--
                }
            }
        }

        if (rows.length() == 0) return null
        return JSONObject().apply {
            put("type", "table")
            put("x", x)
            put("y", y)
            put("w", w)
            put("rows", rows)
        }
    }

    private fun parseRelationships(bytes: ByteArray?): Map<String, String> {
        if (bytes == null) return emptyMap()
        val map = mutableMapOf<String, String>()
        val parser = newXmlParser(bytes)
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "Relationship") {
                val id = parser.getAttributeValue(null, "Id")
                val target = parser.getAttributeValue(null, "Target")
                if (!id.isNullOrBlank() && !target.isNullOrBlank()) {
                    map[id] = target
                }
            }
            event = parser.next()
        }
        return map
    }

    private fun normalizePptPath(baseDir: String, target: String): String {
        val cleaned = target.replace('\\', '/')
        val combined = if (cleaned.startsWith("/")) cleaned.removePrefix("/") else baseDir + cleaned
        val parts = mutableListOf<String>()
        for (segment in combined.split("/")) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(segment)
            }
        }
        return parts.joinToString("/")
    }

    /**
     * Prefers the namespaced OOXML relationship attribute (e.g. r:id or r:embed) over any
     * non-namespaced attribute with the same local name (such as numeric slide id="256").
     */
    private fun findRelationshipAttr(parser: XmlPullParser, localName: String): String? {
        var fallback: String? = null
        for (i in 0 until parser.attributeCount) {
            if (parser.getAttributeName(i) == localName) {
                val ns = parser.getAttributeNamespace(i).orEmpty()
                val value = parser.getAttributeValue(i)
                if (ns.contains("relationships") || ns.isNotEmpty()) {
                    return value
                }
                fallback = value
            }
        }
        return fallback
    }

    private fun newXmlParser(bytes: ByteArray): XmlPullParser {
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        return factory.newPullParser().apply {
            setInput(ByteArrayInputStream(bytes), "UTF-8")
        }
    }
}
