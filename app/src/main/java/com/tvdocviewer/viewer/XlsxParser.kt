package com.tvdocviewer.viewer

import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Ultra-lightweight, streaming 100% offline OOXML (.xlsx) session using XmlPullParser.
 *
 * Optimizations for budget 4K Android TVs:
 * - Streaming XmlPullParser (never builds DOM trees for huge spreadsheets).
 * - Parses ONLY workbook metadata + sharedStrings on open; individual sheets are parsed lazily
 *   and kept in a bounded LruCache(4).
 * - Handles sparse cell coordinates (e.g. "D12"), merged cells, Excel serial dates, and safe
 *   row/column caps (500 rows x 50 cols per sheet) so huge workbooks never freeze or OOM the TV.
 */
class XlsxSession private constructor(
    private val zipFile: ZipFile,
    private val tempFileToDelete: File?,
    private val entryIndex: Map<String, ZipEntry>,
    val sheetNames: List<String>,
    private val sheetPaths: List<String>,
    private val sharedStrings: List<String>,
    private val dateStyleIndices: Set<Int>
) : Closeable {

    val sheetCount: Int get() = sheetPaths.size

    private val zipLock = Any()
    private val cacheLock = Any()
    private val sheetCache = LruCache<Int, String>(4)

    fun getSheetNamesJson(): String {
        val arr = JSONArray()
        sheetNames.forEach { arr.put(it) }
        return arr.toString()
    }

    fun getSheetJson(index: Int): String {
        if (index !in sheetPaths.indices) return "{}"
        synchronized(cacheLock) {
            sheetCache.get(index)?.let { return it }
        }
        val parsed = parseSheetAt(index)
        synchronized(cacheLock) {
            sheetCache.put(index, parsed)
        }
        return parsed
    }

    private fun parseSheetAt(index: Int): String {
        val path = sheetPaths[index]
        val entry = entryIndex[path] ?: return emptySheetJson(sheetNames[index])
        val bytes = synchronized(zipLock) {
            runCatching { zipFile.getInputStream(entry).use { it.readBytes() } }.getOrNull()
        } ?: return emptySheetJson(sheetNames[index])

        val rowsMap = LinkedHashMap<Int, MutableMap<Int, String>>()
        val merges = JSONArray()
        var maxRow = -1
        var maxCol = -1
        var truncated = false

        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        val parser = factory.newPullParser()
        parser.setInput(ByteArrayInputStream(bytes), "UTF-8")

        var currentRowIdx = 0
        var currentColIdx = 0
        var cellType = ""
        var cellStyleIdx = -1
        var inCell = false
        var inValue = false
        var inInlineStr = false
        val valueBuf = StringBuilder()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "row" -> {
                            val rAttr = parser.getAttributeValue(null, "r")?.toIntOrNull()
                            currentRowIdx = if (rAttr != null && rAttr > 0) rAttr - 1 else currentRowIdx
                            currentColIdx = 0
                        }
                        "c" -> {
                            val ref = parser.getAttributeValue(null, "r")
                            val coords = parseCellRef(ref)
                            val rowIdx = coords?.first ?: currentRowIdx
                            val colIdx = coords?.second ?: currentColIdx
                            currentRowIdx = rowIdx
                            currentColIdx = colIdx

                            if (rowIdx >= MAX_ROWS || colIdx >= MAX_COLS) {
                                truncated = true
                                inCell = false
                            } else {
                                inCell = true
                                cellType = parser.getAttributeValue(null, "t").orEmpty()
                                cellStyleIdx = parser.getAttributeValue(null, "s")?.toIntOrNull() ?: -1
                                valueBuf.setLength(0)
                            }
                        }
                        "v" -> if (inCell) inValue = true
                        "is" -> if (inCell) inInlineStr = true
                        "t" -> if (inCell && inInlineStr) inValue = true
                        "mergeCell" -> {
                            val ref = parser.getAttributeValue(null, "ref")
                            parseMergeRange(ref)?.let { (r1, c1, r2, c2) ->
                                if (r1 < MAX_ROWS && c1 < MAX_COLS) {
                                    merges.put(
                                        JSONObject().apply {
                                            put("r1", r1)
                                            put("c1", c1)
                                            put("r2", r2.coerceAtMost(MAX_ROWS - 1))
                                            put("c2", c2.coerceAtMost(MAX_COLS - 1))
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inCell && inValue) {
                        valueBuf.append(parser.text.orEmpty())
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "v", "t" -> inValue = false
                        "is" -> inInlineStr = false
                        "c" -> {
                            if (inCell) {
                                val raw = valueBuf.toString()
                                val display = formatCellValue(raw, cellType, cellStyleIdx)
                                if (display.isNotEmpty()) {
                                    val rowCells = rowsMap.getOrPut(currentRowIdx) { HashMap() }
                                    rowCells[currentColIdx] = display
                                    if (currentRowIdx > maxRow) maxRow = currentRowIdx
                                    if (currentColIdx > maxCol) maxCol = currentColIdx
                                }
                                inCell = false
                            }
                            currentColIdx++
                        }
                        "row" -> currentRowIdx++
                    }
                }
            }
            event = parser.next()
        }

        val rowCount = (maxRow + 1).coerceIn(0, MAX_ROWS)
        val colCount = (maxCol + 1).coerceIn(0, MAX_COLS)

        val rowsJson = JSONArray()
        for (r in 0 until rowCount) {
            val rowCells = rowsMap[r]
            val arr = JSONArray()
            for (c in 0 until colCount) {
                arr.put(rowCells?.get(c).orEmpty())
            }
            rowsJson.put(arr)
        }

        return JSONObject().apply {
            put("name", sheetNames[index])
            put("rowCount", rowCount)
            put("colCount", colCount)
            put("truncated", truncated)
            put("rows", rowsJson)
            put("merges", merges)
        }.toString()
    }

    private fun formatCellValue(raw: String, type: String, styleIdx: Int): String {
        if (raw.isEmpty()) return ""
        return when (type) {
            "s" -> {
                val idx = raw.trim().toIntOrNull()
                if (idx != null && idx in sharedStrings.indices) sharedStrings[idx] else ""
            }
            "b" -> if (raw.trim() == "1") "TRUE" else "FALSE"
            "inlineStr", "str", "e" -> raw
            else -> {
                val num = raw.trim().toDoubleOrNull() ?: return raw
                if (styleIdx in dateStyleIndices && num > 0.0 && num < 2958466.0) {
                    formatExcelSerialDate(num)
                } else if (num == num.toLong().toDouble() && kotlin.math.abs(num) < 1e15) {
                    num.toLong().toString()
                } else {
                    String.format(Locale.US, "%.4f", num).trimEnd('0').trimEnd('.')
                }
            }
        }
    }

    private fun formatExcelSerialDate(serial: Double): String {
        val days = serial.toInt()
        // Excel epoch starts 1899-12-30 (accounting for Excel's 1900 leap-year bug)
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        cal.set(1899, Calendar.DECEMBER, 30, 0, 0, 0)
        cal.add(Calendar.DAY_OF_YEAR, days)
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return fmt.format(cal.time)
    }

    private fun emptySheetJson(name: String): String = JSONObject().apply {
        put("name", name)
        put("rowCount", 0)
        put("colCount", 0)
        put("truncated", false)
        put("rows", JSONArray())
        put("merges", JSONArray())
    }.toString()

    override fun close() {
        synchronized(cacheLock) { sheetCache.evictAll() }
        synchronized(zipLock) { runCatching { zipFile.close() } }
        tempFileToDelete?.let { runCatching { it.delete() } }
    }

    companion object {
        private const val MAX_ROWS = 500
        private const val MAX_COLS = 50

        fun openFile(file: File): XlsxSession {
            val zf = ZipFile(file)
            return try {
                openZip(zf, tempFile = null)
            } catch (e: Exception) {
                runCatching { zf.close() }
                throw e
            }
        }

        fun openStream(inputStream: InputStream, cacheDir: File): XlsxSession {
            val tmp = File(cacheDir, "tvdoc_active_${System.currentTimeMillis()}.xlsx")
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

        private fun openZip(zipFile: ZipFile, tempFile: File?): XlsxSession {
            val index = mutableMapOf<String, ZipEntry>()
            val entriesEnum = zipFile.entries()
            while (entriesEnum.hasMoreElements()) {
                val entry = entriesEnum.nextElement()
                if (!entry.isDirectory) {
                    index[entry.name.replace('\\', '/').trimStart('/').lowercase()] = entry
                }
            }

            fun readEntry(key: String): ByteArray? {
                val e = index[key] ?: return null
                return zipFile.getInputStream(e).use { it.readBytes() }
            }

            val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }

            // 1. Parse workbook relationships
            val rels = mutableMapOf<String, String>()
            readEntry("xl/_rels/workbook.xml.rels")?.let { bytes ->
                val p = factory.newPullParser().apply { setInput(ByteArrayInputStream(bytes), "UTF-8") }
                var ev = p.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    if (ev == XmlPullParser.START_TAG && p.name == "Relationship") {
                        val id = p.getAttributeValue(null, "Id")
                        val target = p.getAttributeValue(null, "Target")
                        if (!id.isNullOrBlank() && !target.isNullOrBlank()) rels[id] = target
                    }
                    ev = p.next()
                }
            }

            // 2. Parse sheet list from xl/workbook.xml
            val sheetNames = mutableListOf<String>()
            val sheetPaths = mutableListOf<String>()
            readEntry("xl/workbook.xml")?.let { bytes ->
                val p = factory.newPullParser().apply { setInput(ByteArrayInputStream(bytes), "UTF-8") }
                var ev = p.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    if (ev == XmlPullParser.START_TAG && p.name == "sheet") {
                        val name = p.getAttributeValue(null, "name") ?: "Sheet ${sheetNames.size + 1}"
                        val rId = findRelAttr(p, "id")
                        val target = rId?.let { rels[it] }
                        val path = target?.let { normalizeXlPath("xl/", it).lowercase() }
                        if (path != null && index.containsKey(path)) {
                            sheetNames.add(name)
                            sheetPaths.add(path)
                        }
                    }
                    ev = p.next()
                }
            }

            if (sheetPaths.isEmpty()) {
                index.keys
                    .filter { it.startsWith("xl/worksheets/sheet") && it.endsWith(".xml") }
                    .sortedBy { it.removePrefix("xl/worksheets/sheet").removeSuffix(".xml").toIntOrNull() ?: 9999 }
                    .forEachIndexed { idx, p ->
                        sheetNames.add("Sheet ${idx + 1}")
                        sheetPaths.add(p)
                    }
            }

            // 3. Stream-parse xl/sharedStrings.xml
            val sharedStrings = parseSharedStrings(readEntry("xl/sharedstrings.xml"), factory)

            // 4. Parse date cell style indices from xl/styles.xml
            val dateStyleIndices = parseDateStyleIndices(readEntry("xl/styles.xml"), factory)

            return XlsxSession(
                zipFile = zipFile,
                tempFileToDelete = tempFile,
                entryIndex = index,
                sheetNames = sheetNames,
                sheetPaths = sheetPaths,
                sharedStrings = sharedStrings,
                dateStyleIndices = dateStyleIndices
            )
        }

        private fun parseSharedStrings(bytes: ByteArray?, factory: XmlPullParserFactory): List<String> {
            if (bytes == null) return emptyList()
            val list = ArrayList<String>(256)
            val p = factory.newPullParser().apply { setInput(ByteArrayInputStream(bytes), "UTF-8") }
            var inSi = false
            var inT = false
            var inPhonetic = false
            val sb = StringBuilder()

            var ev = p.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                when (ev) {
                    XmlPullParser.START_TAG -> when (p.name) {
                        "si" -> { inSi = true; sb.setLength(0) }
                        "rPh" -> inPhonetic = true
                        "t" -> if (inSi && !inPhonetic) inT = true
                    }
                    XmlPullParser.TEXT -> if (inT) sb.append(p.text.orEmpty())
                    XmlPullParser.END_TAG -> when (p.name) {
                        "t" -> inT = false
                        "rPh" -> inPhonetic = false
                        "si" -> { list.add(sb.toString()); inSi = false }
                    }
                }
                ev = p.next()
            }
            return list
        }

        private fun parseDateStyleIndices(bytes: ByteArray?, factory: XmlPullParserFactory): Set<Int> {
            if (bytes == null) return emptySet()
            val customDateFmts = mutableSetOf<Int>()
            val dateStyleIndices = mutableSetOf<Int>()
            val p = factory.newPullParser().apply { setInput(ByteArrayInputStream(bytes), "UTF-8") }

            var inCellXfs = false
            var xfIdx = 0
            var ev = p.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                when (ev) {
                    XmlPullParser.START_TAG -> when (p.name) {
                        "numFmt" -> {
                            val id = p.getAttributeValue(null, "numFmtId")?.toIntOrNull()
                            val code = p.getAttributeValue(null, "formatCode")?.lowercase().orEmpty()
                            if (id != null && (code.contains("yy") || code.contains("dd") || code.contains("mm/"))) {
                                customDateFmts.add(id)
                            }
                        }
                        "cellXfs" -> { inCellXfs = true; xfIdx = 0 }
                        "xf" -> if (inCellXfs) {
                            val fmtId = p.getAttributeValue(null, "numFmtId")?.toIntOrNull() ?: 0
                            if (fmtId in 14..22 || fmtId in 45..47 || fmtId in customDateFmts) {
                                dateStyleIndices.add(xfIdx)
                            }
                            xfIdx++
                        }
                    }
                    XmlPullParser.END_TAG -> if (p.name == "cellXfs") inCellXfs = false
                }
                ev = p.next()
            }
            return dateStyleIndices
        }

        private fun parseCellRef(ref: String?): Pair<Int, Int>? {
            if (ref.isNullOrEmpty()) return null
            var col = 0
            var i = 0
            while (i < ref.length && ref[i].isLetter()) {
                col = col * 26 + (ref[i].uppercaseChar() - 'A' + 1)
                i++
            }
            val row = ref.substring(i).toIntOrNull() ?: return null
            if (col <= 0 || row <= 0) return null
            return (row - 1) to (col - 1)
        }

        private fun parseMergeRange(ref: String?): Quad? {
            if (ref.isNullOrEmpty() || !ref.contains(':')) return null
            val parts = ref.split(':')
            if (parts.size != 2) return null
            val start = parseCellRef(parts[0]) ?: return null
            val end = parseCellRef(parts[1]) ?: return null
            return Quad(start.first, start.second, end.first, end.second)
        }

        private data class Quad(val r1: Int, val c1: Int, val r2: Int, val c2: Int)

        private fun findRelAttr(p: XmlPullParser, localName: String): String? {
            var fallback: String? = null
            for (i in 0 until p.attributeCount) {
                if (p.getAttributeName(i) == localName) {
                    val ns = p.getAttributeNamespace(i).orEmpty()
                    val v = p.getAttributeValue(i)
                    if (ns.contains("relationships") || ns.isNotEmpty()) return v
                    fallback = v
                }
            }
            return fallback
        }

        private fun normalizeXlPath(baseDir: String, target: String): String {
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
    }
}
