package com.tvdocviewer.viewer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilder
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Fast, low-memory, 100% offline OOXML (.pptx) session.
 *
 * Key performance optimizations for budget 4K Android TVs:
 * - Keeps random-access ZipFile open without loading media files into RAM.
 * - Parses ONLY presentation.xml + theme on open (Slide 1 appears in ~1 second).
 * - Parses each slide lazily on demand and caches only tiny (~3 KB) slide JSON.
 * - Never Base64-encodes images; references them via `https://pptx.local/<mediaPath>`
 *   so WebView fetches binary streams directly from ZipFile and caches shared backgrounds/logos.
 */
class PptxSession private constructor(
    private val zipFile: ZipFile,
    private val tempFileToDelete: File?,
    private val entryIndex: Map<String, ZipEntry>,
    val widthPx: Double,
    val heightPx: Double,
    private val slidePaths: List<String>,
    private val themeColors: Map<String, String>
) : Closeable {

    val slideCount: Int get() = slidePaths.size

    private val zipLock = Any()
    private val cacheLock = Any()
    private val xmlBuilderLocal = object : ThreadLocal<DocumentBuilder>() {
        override fun initialValue(): DocumentBuilder {
            return DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
            }.newDocumentBuilder()
        }
    }

    private val masterCache = ConcurrentHashMap<String, TemplateLayer>()
    private val layoutCache = ConcurrentHashMap<String, TemplateLayer>()
    private val layoutToMaster = ConcurrentHashMap<String, String>()
    private val slideJsonCache = LruCache<Int, String>(20)

    fun getSlideJson(index: Int): String {
        if (index < 0 || index >= slidePaths.size) return ""
        synchronized(cacheLock) {
            slideJsonCache.get(index)?.let { return it }
        }
        val parsed = parseSlideAt(index)
        synchronized(cacheLock) {
            slideJsonCache.put(index, parsed)
        }
        return parsed
    }

    /**
     * Reads a media entry (e.g. `ppt/media/image1.png`) directly from the ZIP archive for
     * WebView's shouldInterceptRequest. Oversized raster images (>1.8 MB) are downsampled to
     * max 1920px so huge embedded camera photos cannot cause OOM on 1.5-2 GB RAM TVs.
     */
    fun readMedia(normalizedPath: String): Pair<String, ByteArray>? {
        val key = normalizedPath.trimStart('/').lowercase()
        val bytes = readEntryBytes(key) ?: return null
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
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts) ?: return null
            try {
                val out = ByteArrayOutputStream()
                val keepPng = isPng && bmp.hasAlpha()
                if (keepPng) {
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
        synchronized(cacheLock) {
            slideJsonCache.evictAll()
        }
        masterCache.clear()
        layoutCache.clear()
        synchronized(zipLock) {
            runCatching { zipFile.close() }
        }
        tempFileToDelete?.let { runCatching { it.delete() } }
    }

    private fun readEntryBytes(normalizedKey: String): ByteArray? {
        val entry = entryIndex[normalizedKey] ?: return null
        return synchronized(zipLock) {
            runCatching {
                zipFile.getInputStream(entry).use { it.readBytes() }
            }.getOrNull()
        }
    }

    private fun parseXml(bytes: ByteArray?): Document? {
        if (bytes == null) return null
        return runCatching {
            val builder = xmlBuilderLocal.get() ?: return null
            builder.reset()
            builder.parse(ByteArrayInputStream(bytes))
        }.getOrNull()
    }

    private fun parseSlideAt(index: Int): String {
        val slidePath = slidePaths[index]
        val slideBytes = readEntryBytes(slidePath) ?: return "{\"elements\":[]}"
        val slideRelsBytes = readEntryBytes(relsPathFor(slidePath))
        val slideRelItems = parseRelationshipsByType(slideRelsBytes)
        val slideRels = slideRelItems.associate { it.id to it.target }

        val layoutTarget = slideRelItems
            .firstOrNull { it.type.contains("slideLayout", ignoreCase = true) }?.target
        val layoutPath = layoutTarget?.let { normalizePptPath(parentDirOf(slidePath), it).lowercase() }

        val (layoutLayer, masterLayer) = if (layoutPath != null && entryIndex.containsKey(layoutPath)) {
            getLayoutAndMaster(layoutPath)
        } else {
            null to null
        }

        val mergedPlaceholders = mergePlaceholderMaps(
            masterLayer?.placeholders.orEmpty(),
            layoutLayer?.placeholders.orEmpty()
        )

        val slideObj = parseSlideDocument(
            slideBytes = slideBytes,
            slideDir = parentDirOf(slidePath),
            slideRels = slideRels,
            masterLayer = masterLayer,
            layoutLayer = layoutLayer,
            placeholders = mergedPlaceholders,
            masterTxStyles = masterLayer?.txStyles ?: MasterTextStyles()
        )
        return slideObj.toString()
    }

    private fun getMasterLayer(masterPath: String): TemplateLayer {
        return masterCache.getOrPut(masterPath) {
            parseTemplateLayer(masterPath, parentPlaceholders = emptyMap())
        }
    }

    private fun getLayoutAndMaster(layoutPath: String): Pair<TemplateLayer, TemplateLayer?> {
        val masterPath = layoutToMaster.getOrPut(layoutPath) {
            val rels = parseRelationshipsByType(readEntryBytes(relsPathFor(layoutPath)))
            val target = rels.firstOrNull { it.type.contains("slideMaster", ignoreCase = true) }?.target
            if (target != null) normalizePptPath(parentDirOf(layoutPath), target).lowercase() else ""
        }
        val masterLayer = if (masterPath.isNotEmpty() && entryIndex.containsKey(masterPath)) {
            getMasterLayer(masterPath)
        } else null

        val layoutLayer = layoutCache.getOrPut(layoutPath) {
            parseTemplateLayer(layoutPath, parentPlaceholders = masterLayer?.placeholders.orEmpty())
        }
        return layoutLayer to masterLayer
    }

    private fun parseTemplateLayer(
        xmlPath: String,
        parentPlaceholders: Map<String, PlaceholderDef>
    ): TemplateLayer {
        val doc = parseXml(readEntryBytes(xmlPath))
            ?: return TemplateLayer(BackgroundSpec(), emptyList(), emptyMap())
        val root = doc.documentElement
        val dir = parentDirOf(xmlPath)
        val rels = parseRelationshipsByType(readEntryBytes(relsPathFor(xmlPath))).associate { it.id to it.target }

        val txStyles = parseMasterTxStyles(firstChild(root, "txStyles"))
        val cSld = firstChild(root, "cSld")
            ?: return TemplateLayer(BackgroundSpec(), emptyList(), emptyMap(), txStyles)
        val bg = parseBackground(firstChild(cSld, "bg"), dir, rels)

        val placeholders = mutableMapOf<String, PlaceholderDef>()
        val staticElements = mutableListOf<JSONObject>()

        val spTree = firstChild(cSld, "spTree")
        if (spTree != null) {
            extractSpTreeElements(
                container = spTree,
                transform = GroupTransform(),
                baseDir = dir,
                rels = rels,
                placeholders = parentPlaceholders,
                masterTxStyles = txStyles,
                isTemplate = true,
                outElements = staticElements,
                outPlaceholders = placeholders
            )
        }
        return TemplateLayer(bg, staticElements, placeholders, txStyles)
    }

    private fun parseMasterTxStyles(txStylesEl: Element?): MasterTextStyles {
        if (txStylesEl == null) return MasterTextStyles()
        return MasterTextStyles(
            titleLevels = parseListStyleLevels(firstChild(txStylesEl, "titleStyle")),
            bodyLevels = parseListStyleLevels(firstChild(txStylesEl, "bodyStyle")),
            otherLevels = parseListStyleLevels(firstChild(txStylesEl, "otherStyle"))
        )
    }

    private fun parseListStyleLevels(container: Element?): Map<Int, LevelStyle> {
        if (container == null) return emptyMap()
        val map = mutableMapOf<Int, LevelStyle>()
        for (lvl in 0..8) {
            val pPr = firstChild(container, "lvl${lvl + 1}pPr") ?: continue
            val defRPr = firstChild(pPr, "defRPr")
            val sz = defRPr?.getAttribute("sz")?.toDoubleOrNull()?.div(100.0)
            val color = defRPr?.let { firstChild(it, "solidFill") }
                ?.let { resolveColorFromContainer(it, themeColors) }
            val bold = when (defRPr?.getAttribute("b")) {
                "1" -> true
                "0" -> false
                else -> null
            }
            val align = when (pPr.getAttribute("algn")) {
                "ctr" -> "center"
                "r" -> "right"
                "just" -> "justify"
                "l" -> "left"
                else -> null
            }
            map[lvl] = LevelStyle(fontPt = sz, color = color, align = align, bold = bold)
        }
        return map
    }

    private fun parseSlideDocument(
        slideBytes: ByteArray,
        slideDir: String,
        slideRels: Map<String, String>,
        masterLayer: TemplateLayer?,
        layoutLayer: TemplateLayer?,
        placeholders: Map<String, PlaceholderDef>,
        masterTxStyles: MasterTextStyles
    ): JSONObject {
        val doc = parseXml(slideBytes) ?: return JSONObject().put("elements", JSONArray())
        val root = doc.documentElement
        val showMasterSp = root.getAttribute("showMasterSp") != "0"

        val cSld = firstChild(root, "cSld")
        val slideBg = parseBackground(cSld?.let { firstChild(it, "bg") }, slideDir, slideRels)
        val effectiveBg = when {
            !slideBg.isEmpty -> slideBg
            layoutLayer != null && !layoutLayer.background.isEmpty -> layoutLayer.background
            masterLayer != null && !masterLayer.background.isEmpty -> masterLayer.background
            else -> BackgroundSpec(color = themeColors["bg1"] ?: "#FFFFFF")
        }

        val allElements = mutableListOf<JSONObject>()
        if (showMasterSp) {
            masterLayer?.staticElements?.let { allElements.addAll(it) }
            layoutLayer?.staticElements?.let { allElements.addAll(it) }
        }

        val spTree = cSld?.let { firstChild(it, "spTree") }
        if (spTree != null) {
            extractSpTreeElements(
                container = spTree,
                transform = GroupTransform(),
                baseDir = slideDir,
                rels = slideRels,
                placeholders = placeholders,
                masterTxStyles = masterTxStyles,
                isTemplate = false,
                outElements = allElements,
                outPlaceholders = null
            )
        }

        val elementsArr = JSONArray()
        allElements.forEach { elementsArr.put(it) }

        return JSONObject().apply {
            effectiveBg.color?.let { put("bg", it) }
            effectiveBg.gradient?.let { put("bgGradient", it) }
            effectiveBg.imageUrl?.let { put("bgImage", it) }
            put("elements", elementsArr)
        }
    }

    private fun extractSpTreeElements(
        container: Element,
        transform: GroupTransform,
        baseDir: String,
        rels: Map<String, String>,
        placeholders: Map<String, PlaceholderDef>,
        masterTxStyles: MasterTextStyles,
        isTemplate: Boolean,
        outElements: MutableList<JSONObject>,
        outPlaceholders: MutableMap<String, PlaceholderDef>?
    ) {
        val children = container.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType != Node.ELEMENT_NODE) continue
            val el = node as Element
            when (localName(el)) {
                "sp" -> {
                    val phKey = extractPlaceholderKeys(el)
                    if (isTemplate && phKey.isNotEmpty()) {
                        val spPr = firstChild(el, "spPr")
                        val rect = parseXfrm(spPr?.let { firstChild(it, "xfrm") })?.let { transform.apply(it) }
                        val txBody = firstChild(el, "txBody")
                        val bodyPr = txBody?.let { firstChild(it, "bodyPr") }
                        val anchor = bodyPr?.getAttribute("anchor")?.ifEmpty { null }
                        val levels = parseListStyleLevels(txBody?.let { firstChild(it, "lstStyle") })
                        val def = PlaceholderDef(rect = rect, levelStyles = levels, anchor = anchor)
                        phKey.forEach { k -> outPlaceholders?.put(k, def) }
                    } else {
                        parseShape(el, transform, baseDir, rels, placeholders, masterTxStyles)
                            ?.let { outElements.add(it) }
                    }
                }
                "pic" -> {
                    parsePicture(el, transform, baseDir, rels, placeholders)
                        ?.let { outElements.add(it) }
                }
                "graphicFrame" -> {
                    if (!isTemplate) {
                        parseTableFrame(el, transform)?.let { outElements.add(it) }
                    }
                }
                "grpSp" -> {
                    val grpSpPr = firstChild(el, "grpSpPr")
                    val xfrm = grpSpPr?.let { firstChild(it, "xfrm") }
                    val childTransform = if (xfrm != null) {
                        val off = firstChild(xfrm, "off")
                        val ext = firstChild(xfrm, "ext")
                        val chOff = firstChild(xfrm, "chOff")
                        val chExt = firstChild(xfrm, "chExt")
                        val ox = (off?.getAttribute("x")?.toDoubleOrNull() ?: 0.0) / EMU_PER_PX
                        val oy = (off?.getAttribute("y")?.toDoubleOrNull() ?: 0.0) / EMU_PER_PX
                        val ow = (ext?.getAttribute("cx")?.toDoubleOrNull() ?: 0.0) / EMU_PER_PX
                        val oh = (ext?.getAttribute("cy")?.toDoubleOrNull() ?: 0.0) / EMU_PER_PX
                        val cox = (chOff?.getAttribute("x")?.toDoubleOrNull() ?: 0.0) / EMU_PER_PX
                        val coy = (chOff?.getAttribute("y")?.toDoubleOrNull() ?: 0.0) / EMU_PER_PX
                        val cow = (chExt?.getAttribute("cx")?.toDoubleOrNull() ?: 0.0) / EMU_PER_PX
                        val coh = (chExt?.getAttribute("cy")?.toDoubleOrNull() ?: 0.0) / EMU_PER_PX
                        transform.compose(ox, oy, ow, oh, cox, coy, cow, coh)
                    } else {
                        transform
                    }
                    extractSpTreeElements(
                        container = el,
                        transform = childTransform,
                        baseDir = baseDir,
                        rels = rels,
                        placeholders = placeholders,
                        masterTxStyles = masterTxStyles,
                        isTemplate = isTemplate,
                        outElements = outElements,
                        outPlaceholders = outPlaceholders
                    )
                }
                "cxnSp" -> {
                    parseConnector(el, transform)?.let { outElements.add(it) }
                }
            }
        }
    }

    private fun parseShape(
        spEl: Element,
        transform: GroupTransform,
        baseDir: String,
        rels: Map<String, String>,
        placeholders: Map<String, PlaceholderDef>,
        masterTxStyles: MasterTextStyles
    ): JSONObject? {
        val phKeys = extractPlaceholderKeys(spEl)
        val inherited = phKeys.firstNotNullOfOrNull { placeholders[it] }
        val phType = extractPlaceholderType(spEl)

        val spPr = firstChild(spEl, "spPr")
        val ownRect = parseXfrm(spPr?.let { firstChild(it, "xfrm") })?.let { transform.apply(it) }
        val rect = ownRect ?: inherited?.rect ?: return null
        if (rect.w <= 0.5 && rect.h <= 0.5) return null

        var fillColor: String? = null
        var fillGradient: String? = null
        var fillImage: String? = null
        var borderColor: String? = null
        var borderWidthPx = 0.0
        var geom = "rect"

        if (spPr != null) {
            firstChild(spPr, "prstGeom")?.getAttribute("prst")?.takeIf { it.isNotEmpty() }?.let {
                geom = it
            }
            if (firstChild(spPr, "noFill") == null) {
                firstChild(spPr, "solidFill")?.let { fillColor = resolveColorFromContainer(it, themeColors) }
                firstChild(spPr, "gradFill")?.let { fillGradient = parseGradientCss(it, themeColors) }
                firstChild(spPr, "blipFill")?.let { fillImage = resolveBlipUrl(it, baseDir, rels) }
            }
            firstChild(spPr, "ln")?.let { ln ->
                if (firstChild(ln, "noFill") == null) {
                    val wEmu = ln.getAttribute("w").toDoubleOrNull() ?: 12700.0
                    borderWidthPx = (wEmu / EMU_PER_PX).coerceIn(1.0, 12.0)
                    firstChild(ln, "solidFill")?.let { borderColor = resolveColorFromContainer(it, themeColors) }
                }
            }
        }

        val styleEl = firstChild(spEl, "style")
        if (fillColor == null && fillGradient == null && fillImage == null &&
            spPr?.let { firstChild(it, "noFill") } == null && styleEl != null
        ) {
            val fillRef = firstChild(styleEl, "fillRef")
            val idx = fillRef?.getAttribute("idx")?.toIntOrNull() ?: 0
            if (idx > 0 && fillRef != null) {
                fillColor = resolveColorFromContainer(fillRef, themeColors)
            }
        }
        val styleFontColor = styleEl?.let { firstChild(it, "fontRef") }
            ?.let { resolveColorFromContainer(it, themeColors) }

        val txBody = firstChild(spEl, "txBody")
        val bodyPr = txBody?.let { firstChild(it, "bodyPr") }
        val anchor = bodyPr?.getAttribute("anchor")?.ifEmpty { null } ?: inherited?.anchor

        val padL = ((bodyPr?.getAttribute("lIns")?.toDoubleOrNull() ?: 91440.0) / EMU_PER_PX).coerceIn(0.0, 48.0)
        val padT = ((bodyPr?.getAttribute("tIns")?.toDoubleOrNull() ?: 45720.0) / EMU_PER_PX).coerceIn(0.0, 48.0)
        val padR = ((bodyPr?.getAttribute("rIns")?.toDoubleOrNull() ?: 91440.0) / EMU_PER_PX).coerceIn(0.0, 48.0)
        val padB = ((bodyPr?.getAttribute("bIns")?.toDoubleOrNull() ?: 45720.0) / EMU_PER_PX).coerceIn(0.0, 48.0)

        val normAutofit = bodyPr?.let { firstChild(it, "normAutofit") }
        val fontScale = (normAutofit?.getAttribute("fontScale")?.toDoubleOrNull()?.div(100000.0) ?: 1.0)
            .coerceIn(0.35, 1.0)
        val lnSpcReduction = (normAutofit?.getAttribute("lnSpcReduction")?.toDoubleOrNull()?.div(100000.0) ?: 0.0)
            .coerceIn(0.0, 0.5)
        val noWrap = bodyPr?.getAttribute("wrap") == "none"

        val masterLevels = masterTxStyles.levelsForPlaceholder(phType)
        val layoutLevels = inherited?.levelStyles.orEmpty()
        val shapeLevels = parseListStyleLevels(txBody?.let { firstChild(it, "lstStyle") })

        val fallbackSizePt = when (phType) {
            "title", "ctrTitle" -> 32.0
            "subTitle" -> 20.0
            "body", "obj" -> 16.0
            "ftr", "dt", "sldNum" -> 11.0
            else -> 14.0
        }

        val paragraphs = if (txBody != null) {
            parseTextBody(
                txBody = txBody,
                masterLevels = masterLevels,
                layoutLevels = layoutLevels,
                shapeLevels = shapeLevels,
                fallbackSizePt = fallbackSizePt,
                styleFontColor = styleFontColor,
                fontScale = fontScale
            )
        } else {
            JSONArray()
        }

        val hasVisual = fillColor != null || fillGradient != null || fillImage != null || borderColor != null
        if (paragraphs.length() == 0 && !hasVisual) return null

        return JSONObject().apply {
            put("type", "shape")
            put("x", rect.x)
            put("y", rect.y)
            put("w", rect.w)
            put("h", rect.h)
            if (rect.rotDeg != 0.0) put("rot", rect.rotDeg)
            if (geom != "rect") put("geom", geom)
            fillColor?.let { put("fill", it) }
            fillGradient?.let { put("grad", it) }
            fillImage?.let { put("bgImg", it) }
            if (borderColor != null && borderWidthPx > 0.0) {
                put("borderColor", borderColor)
                put("borderWidth", borderWidthPx)
            }
            anchor?.let { put("anchor", it) }
            put("padL", padL)
            put("padT", padT)
            put("padR", padR)
            put("padB", padB)
            if (lnSpcReduction > 0.0) put("lnSpcRed", lnSpcReduction)
            if (noWrap) put("noWrap", true)
            if (paragraphs.length() > 0) put("paragraphs", paragraphs)
        }
    }

    private fun parseConnector(cxnEl: Element, transform: GroupTransform): JSONObject? {
        val spPr = firstChild(cxnEl, "spPr") ?: return null
        val rect = parseXfrm(firstChild(spPr, "xfrm"))?.let { transform.apply(it) } ?: return null
        val ln = firstChild(spPr, "ln")
        val color = ln?.let { firstChild(it, "solidFill") }?.let { resolveColorFromContainer(it, themeColors) }
            ?: firstChild(cxnEl, "style")?.let { firstChild(it, "lnRef") }?.let { resolveColorFromContainer(it, themeColors) }
            ?: "#94A3B8"
        val wPx = ((ln?.getAttribute("w")?.toDoubleOrNull() ?: 12700.0) / EMU_PER_PX).coerceIn(1.0, 8.0)

        return JSONObject().apply {
            put("type", "shape")
            put("x", rect.x)
            put("y", rect.y)
            put("w", rect.w.coerceAtLeast(wPx))
            put("h", rect.h.coerceAtLeast(wPx))
            if (rect.rotDeg != 0.0) put("rot", rect.rotDeg)
            put("fill", color)
        }
    }

    private fun parseTextBody(
        txBody: Element,
        masterLevels: Map<Int, LevelStyle>,
        layoutLevels: Map<Int, LevelStyle>,
        shapeLevels: Map<Int, LevelStyle>,
        fallbackSizePt: Double,
        styleFontColor: String?,
        fontScale: Double
    ): JSONArray {
        val paragraphs = JSONArray()
        val children = txBody.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType != Node.ELEMENT_NODE) continue
            val pEl = node as Element
            if (localName(pEl) != "p") continue

            val pPr = firstChild(pEl, "pPr")
            val lvl = (pPr?.getAttribute("lvl")?.toIntOrNull() ?: 0).coerceIn(0, 8)

            val mStyle = masterLevels[lvl] ?: masterLevels[0]
            val lStyle = layoutLevels[lvl] ?: layoutLevels[0]
            val sStyle = shapeLevels[lvl] ?: shapeLevels[0]
            val merged = (sStyle ?: LevelStyle())
                .mergeOver(lStyle)
                .mergeOver(mStyle)

            val align = when (pPr?.getAttribute("algn")) {
                "ctr" -> "center"
                "r" -> "right"
                "just" -> "justify"
                "l" -> "left"
                else -> merged.align
            }
            val hasBullet = pPr != null && (firstChild(pPr, "buChar") != null || firstChild(pPr, "buAutoNum") != null) &&
                firstChild(pPr, "buNone") == null
            val bulletChar = pPr?.let { firstChild(it, "buChar") }?.getAttribute("char")?.ifEmpty { "•" } ?: "•"

            val lnSpcPct = pPr?.let { firstChild(it, "lnSpc") }?.let { firstChild(it, "spcPct") }
                ?.getAttribute("val")?.toDoubleOrNull()?.div(100000.0)
            val spcAftPt = pPr?.let { firstChild(it, "spcAft") }?.let { firstChild(it, "spcPts") }
                ?.getAttribute("val")?.toDoubleOrNull()?.div(100.0)

            val pDefRPr = pPr?.let { firstChild(it, "defRPr") }
            val pDefSize = pDefRPr?.getAttribute("sz")?.toDoubleOrNull()?.div(100.0)
                ?: merged.fontPt
                ?: (fallbackSizePt - lvl * 2.0).coerceAtLeast(10.0)
            val pDefColor = pDefRPr?.let { firstChild(it, "solidFill") }
                ?.let { resolveColorFromContainer(it, themeColors) }
                ?: merged.color
                ?: styleFontColor
            val pDefBold = when (pDefRPr?.getAttribute("b")) {
                "1" -> true
                "0" -> false
                else -> merged.bold ?: false
            }

            val runs = JSONArray()
            val pKids = pEl.childNodes
            for (j in 0 until pKids.length) {
                val kn = pKids.item(j)
                if (kn.nodeType != Node.ELEMENT_NODE) continue
                val kel = kn as Element
                when (localName(kel)) {
                    "r", "fld" -> {
                        val text = firstChild(kel, "t")?.textContent.orEmpty()
                        if (text.isNotEmpty()) {
                            val rPr = firstChild(kel, "rPr")
                            val bold = when (rPr?.getAttribute("b")) {
                                "1" -> true
                                "0" -> false
                                else -> pDefBold
                            }
                            val italic = rPr?.getAttribute("i") == "1"
                            val rawSizePt = rPr?.getAttribute("sz")?.toDoubleOrNull()?.div(100.0) ?: pDefSize
                            val finalSizePt = (rawSizePt * fontScale).coerceAtLeast(6.0)
                            val color = rPr?.let { firstChild(it, "solidFill") }
                                ?.let { resolveColorFromContainer(it, themeColors) } ?: pDefColor
                            runs.put(
                                JSONObject().apply {
                                    put("text", text)
                                    if (bold) put("bold", true)
                                    if (italic) put("italic", true)
                                    put("sizePt", finalSizePt)
                                    if (color != null) put("color", color)
                                }
                            )
                        }
                    }
                    "br" -> runs.put(JSONObject().apply { put("br", true) })
                }
            }

            if (runs.length() > 0) {
                paragraphs.put(
                    JSONObject().apply {
                        put("runs", runs)
                        if (align != null) put("align", align)
                        if (hasBullet) {
                            put("bullet", true)
                            put("bulletChar", bulletChar)
                        }
                        if (lvl > 0) put("lvl", lvl)
                        if (lnSpcPct != null) put("lnSpc", lnSpcPct)
                        if (spcAftPt != null) put("spcAft", spcAftPt)
                    }
                )
            }
        }
        return paragraphs
    }

    private fun parsePicture(
        picEl: Element,
        transform: GroupTransform,
        baseDir: String,
        rels: Map<String, String>,
        placeholders: Map<String, PlaceholderDef>
    ): JSONObject? {
        val spPr = firstChild(picEl, "spPr")
        val phKeys = extractPlaceholderKeys(picEl)
        val inherited = phKeys.firstNotNullOfOrNull { placeholders[it] }
        val rect = parseXfrm(spPr?.let { firstChild(it, "xfrm") })?.let { transform.apply(it) }
            ?: inherited?.rect ?: return null
        val blipFill = firstChild(picEl, "blipFill") ?: return null
        val mediaUrl = resolveBlipUrl(blipFill, baseDir, rels) ?: return null

        return JSONObject().apply {
            put("type", "image")
            put("x", rect.x)
            put("y", rect.y)
            put("w", rect.w)
            put("h", rect.h)
            if (rect.rotDeg != 0.0) put("rot", rect.rotDeg)
            put("src", mediaUrl)
        }
    }

    private fun parseTableFrame(frameEl: Element, transform: GroupTransform): JSONObject? {
        val tbl = firstDescendant(frameEl, "tbl") ?: return null
        val xfrm = firstChild(frameEl, "xfrm")
        val rect = parseXfrm(xfrm)?.let { transform.apply(it) } ?: RectD(40.0, 80.0, 880.0, 300.0)

        val rows = JSONArray()
        forEachDirectChild(tbl, "tr") { tr ->
            val rowArr = JSONArray()
            forEachDirectChild(tr, "tc") { tc ->
                val sb = StringBuilder()
                forEachDescendant(tc, "t") { t -> sb.append(t.textContent.orEmpty()) }
                val tcPr = firstChild(tc, "tcPr")
                val bg = tcPr?.let { firstChild(it, "solidFill") }?.let { resolveColorFromContainer(it, themeColors) }
                rowArr.put(
                    JSONObject().apply {
                        put("text", sb.toString().trim())
                        if (bg != null) put("bg", bg)
                    }
                )
            }
            if (rowArr.length() > 0) rows.put(rowArr)
        }

        if (rows.length() == 0) return null
        return JSONObject().apply {
            put("type", "table")
            put("x", rect.x)
            put("y", rect.y)
            put("w", rect.w)
            put("h", rect.h)
            put("rows", rows)
        }
    }

    private fun parseBackground(bgEl: Element?, baseDir: String, rels: Map<String, String>): BackgroundSpec {
        if (bgEl == null) return BackgroundSpec()
        val bgPr = firstChild(bgEl, "bgPr")
        if (bgPr != null) {
            val solid = firstChild(bgPr, "solidFill")?.let { resolveColorFromContainer(it, themeColors) }
            val grad = firstChild(bgPr, "gradFill")?.let { parseGradientCss(it, themeColors) }
            val img = firstChild(bgPr, "blipFill")?.let { resolveBlipUrl(it, baseDir, rels) }
            return BackgroundSpec(color = solid, gradient = grad, imageUrl = img)
        }
        val bgRef = firstChild(bgEl, "bgRef")
        if (bgRef != null) {
            val color = resolveColorFromContainer(bgRef, themeColors)
            return BackgroundSpec(color = color)
        }
        return BackgroundSpec()
    }

    private fun resolveBlipUrl(blipFillEl: Element, baseDir: String, rels: Map<String, String>): String? {
        val blip = firstChild(blipFillEl, "blip") ?: return null
        val embedId = findRelationshipAttr(blip, "embed") ?: return null
        val target = rels[embedId] ?: return null
        val mediaPath = normalizePptPath(baseDir, target).lowercase()
        if (!entryIndex.containsKey(mediaPath)) return null
        return "https://$PPTX_MEDIA_HOST/$mediaPath"
    }

    private fun parseRelationshipsByType(bytes: ByteArray?): List<RelItem> {
        if (bytes == null) return emptyList()
        val doc = parseXml(bytes) ?: return emptyList()
        val list = mutableListOf<RelItem>()
        forEachDescendant(doc.documentElement, "Relationship") { el ->
            val id = el.getAttribute("Id")
            val type = el.getAttribute("Type")
            val target = el.getAttribute("Target")
            if (id.isNotBlank() && target.isNotBlank()) {
                list.add(RelItem(id, type, target))
            }
        }
        return list
    }

    private data class RectD(val x: Double, val y: Double, val w: Double, val h: Double, val rotDeg: Double = 0.0)

    private data class GroupTransform(
        val offsetX: Double = 0.0,
        val offsetY: Double = 0.0,
        val scaleX: Double = 1.0,
        val scaleY: Double = 1.0
    ) {
        fun apply(r: RectD): RectD = RectD(
            x = offsetX + r.x * scaleX,
            y = offsetY + r.y * scaleY,
            w = r.w * scaleX,
            h = r.h * scaleY,
            rotDeg = r.rotDeg
        )

        fun compose(
            childOffX: Double, childOffY: Double, childW: Double, childH: Double,
            chOffX: Double, chOffY: Double, chW: Double, chH: Double
        ): GroupTransform {
            val mappedOffX = offsetX + childOffX * scaleX
            val mappedOffY = offsetY + childOffY * scaleY
            val mappedW = childW * scaleX
            val mappedH = childH * scaleY
            val sx = if (chW > 0.0) mappedW / chW else scaleX
            val sy = if (chH > 0.0) mappedH / chH else scaleY
            return GroupTransform(
                offsetX = mappedOffX - chOffX * sx,
                offsetY = mappedOffY - chOffY * sy,
                scaleX = sx,
                scaleY = sy
            )
        }
    }

    private data class LevelStyle(
        val fontPt: Double? = null,
        val color: String? = null,
        val align: String? = null,
        val bold: Boolean? = null
    ) {
        fun mergeOver(base: LevelStyle?): LevelStyle {
            if (base == null) return this
            return LevelStyle(
                fontPt = fontPt ?: base.fontPt,
                color = color ?: base.color,
                align = align ?: base.align,
                bold = bold ?: base.bold
            )
        }
    }

    private data class MasterTextStyles(
        val titleLevels: Map<Int, LevelStyle> = emptyMap(),
        val bodyLevels: Map<Int, LevelStyle> = emptyMap(),
        val otherLevels: Map<Int, LevelStyle> = emptyMap()
    ) {
        fun levelsForPlaceholder(phType: String): Map<Int, LevelStyle> = when (phType) {
            "title", "ctrTitle" -> titleLevels
            "body", "obj", "subTitle" -> bodyLevels
            else -> otherLevels
        }
    }

    private data class PlaceholderDef(
        val rect: RectD?,
        val levelStyles: Map<Int, LevelStyle>,
        val anchor: String?
    )

    private data class BackgroundSpec(
        val color: String? = null,
        val gradient: String? = null,
        val imageUrl: String? = null
    ) {
        val isEmpty: Boolean get() = color == null && gradient == null && imageUrl == null
    }

    private data class TemplateLayer(
        val background: BackgroundSpec,
        val staticElements: List<JSONObject>,
        val placeholders: Map<String, PlaceholderDef>,
        val txStyles: MasterTextStyles = MasterTextStyles()
    )

    private data class RelItem(val id: String, val type: String, val target: String)

    companion object {
        const val PPTX_MEDIA_HOST = "pptx.local"
        private const val EMU_PER_PX = 9525.0
        private const val LARGE_IMAGE_THRESHOLD_BYTES = 1_800_000
        private const val MAX_MEDIA_DIMENSION_PX = 1920

        fun openFile(file: File): PptxSession {
            return openZip(ZipFile(file), tempFile = null)
        }

        fun openStream(inputStream: InputStream, cacheDir: File): PptxSession {
            val tmp = File(cacheDir, "tvdoc_active_${System.currentTimeMillis()}.pptx")
            FileOutputStream(tmp).use { out -> inputStream.copyTo(out) }
            return try {
                openZip(ZipFile(tmp), tempFile = tmp)
            } catch (e: Exception) {
                runCatching { tmp.delete() }
                throw e
            }
        }

        private fun openZip(zipFile: ZipFile, tempFile: File?): PptxSession {
            val index = mutableMapOf<String, ZipEntry>()
            val entriesEnum = zipFile.entries()
            while (entriesEnum.hasMoreElements()) {
                val entry = entriesEnum.nextElement()
                if (!entry.isDirectory) {
                    val key = entry.name.replace('\\', '/').trimStart('/').lowercase()
                    index[key] = entry
                }
            }

            val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            fun readBytes(key: String): ByteArray? {
                val e = index[key] ?: return null
                return zipFile.getInputStream(e).use { it.readBytes() }
            }
            fun parseDoc(key: String): Document? {
                val bytes = readBytes(key) ?: return null
                return runCatching { factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes)) }.getOrNull()
            }

            // 1. Parse theme colors (tiny single XML)
            val themeColors = parseThemeColorsStatic(index, ::parseDoc)

            // 2. Parse presentation.xml (slide dimensions & slide order only)
            var slideWidthPx = 960.0
            var slideHeightPx = 540.0
            val slideRelIds = mutableListOf<String>()

            parseDoc("ppt/presentation.xml")?.let { d ->
                val sldSz = firstDescendant(d.documentElement, "sldSz")
                if (sldSz != null) {
                    val cx = sldSz.getAttribute("cx").toDoubleOrNull()
                    val cy = sldSz.getAttribute("cy").toDoubleOrNull()
                    if (cx != null && cy != null && cx > 0 && cy > 0) {
                        slideWidthPx = cx / EMU_PER_PX
                        slideHeightPx = cy / EMU_PER_PX
                    }
                }
                forEachDescendant(d.documentElement, "sldId") { sldIdEl ->
                    val rId = findRelationshipAttr(sldIdEl, "id")
                    if (!rId.isNullOrBlank()) slideRelIds.add(rId)
                }
            }

            val presRels = mutableMapOf<String, String>()
            parseDoc("ppt/_rels/presentation.xml.rels")?.let { d ->
                forEachDescendant(d.documentElement, "Relationship") { el ->
                    val id = el.getAttribute("Id")
                    val target = el.getAttribute("Target")
                    if (id.isNotBlank() && target.isNotBlank()) presRels[id] = target
                }
            }

            val resolvedFromRels = slideRelIds.mapNotNull { rId ->
                presRels[rId]?.let { target -> normalizePptPath("ppt/", target).lowercase() }
            }.filter { index.containsKey(it) }

            val slidePaths = if (resolvedFromRels.isNotEmpty()) {
                resolvedFromRels
            } else {
                index.keys
                    .filter { it.startsWith("ppt/slides/slide") && it.endsWith(".xml") }
                    .sortedBy {
                        it.removePrefix("ppt/slides/slide")
                            .removeSuffix(".xml")
                            .toIntOrNull() ?: 9999
                    }
            }

            return PptxSession(
                zipFile = zipFile,
                tempFileToDelete = tempFile,
                entryIndex = index,
                widthPx = slideWidthPx,
                heightPx = slideHeightPx,
                slidePaths = slidePaths,
                themeColors = themeColors
            )
        }

        private fun parseThemeColorsStatic(
            index: Map<String, ZipEntry>,
            parseDoc: (String) -> Document?
        ): Map<String, String> {
            val map = mutableMapOf(
                "dk1" to "#000000",
                "lt1" to "#FFFFFF",
                "dk2" to "#1F2937",
                "lt2" to "#F3F4F6",
                "accent1" to "#2563EB",
                "accent2" to "#EA580C",
                "accent3" to "#64748B",
                "accent4" to "#CA8A04",
                "accent5" to "#0284C7",
                "accent6" to "#16A34A"
            )
            val themePath = index.keys.firstOrNull { it.startsWith("ppt/theme/theme") && it.endsWith(".xml") }
            val doc = themePath?.let { parseDoc(it) }
            val clrScheme = doc?.let { firstDescendant(it.documentElement, "clrScheme") }
            if (clrScheme != null) {
                val children = clrScheme.childNodes
                for (i in 0 until children.length) {
                    val n = children.item(i)
                    if (n.nodeType != Node.ELEMENT_NODE) continue
                    val el = n as Element
                    val name = localName(el)
                    val srgb = firstChild(el, "srgbClr")?.getAttribute("val")
                    val sys = firstChild(el, "sysClr")?.getAttribute("lastClr")
                    val hex = (srgb?.ifEmpty { null } ?: sys?.ifEmpty { null })
                    if (hex != null) map[name] = "#$hex"
                }
            }
            map["tx1"] = map["dk1"] ?: "#000000"
            map["bg1"] = map["lt1"] ?: "#FFFFFF"
            map["tx2"] = map["dk2"] ?: "#1F2937"
            map["bg2"] = map["lt2"] ?: "#F3F4F6"
            return map
        }

        private fun mergePlaceholderMaps(
            base: Map<String, PlaceholderDef>,
            override: Map<String, PlaceholderDef>
        ): Map<String, PlaceholderDef> {
            val result = base.toMutableMap()
            for ((k, ov) in override) {
                val b = result[k]
                if (b == null) {
                    result[k] = ov
                } else {
                    val mergedLevels = b.levelStyles.toMutableMap()
                    for ((lvl, st) in ov.levelStyles) {
                        mergedLevels[lvl] = st.mergeOver(mergedLevels[lvl])
                    }
                    result[k] = PlaceholderDef(
                        rect = ov.rect ?: b.rect,
                        levelStyles = mergedLevels,
                        anchor = ov.anchor ?: b.anchor
                    )
                }
            }
            return result
        }

        private fun resolveColorFromContainer(container: Element, themeColors: Map<String, String>): String? {
            val colorEl = firstChild(container, "srgbClr")
                ?: firstChild(container, "schemeClr")
                ?: firstChild(container, "sysClr")
                ?: return null

            val baseHex = when (localName(colorEl)) {
                "srgbClr" -> colorEl.getAttribute("val").takeIf { it.length == 6 }?.let { "#$it" }
                "sysClr" -> colorEl.getAttribute("lastClr").takeIf { it.length == 6 }?.let { "#$it" }
                "schemeClr" -> themeColors[colorEl.getAttribute("val")]
                else -> null
            } ?: return null

            return applyColorTransforms(baseHex, colorEl)
        }

        private fun applyColorTransforms(hex: String, colorEl: Element): String {
            val clean = hex.removePrefix("#")
            if (clean.length != 6) return hex
            var r = clean.substring(0, 2).toIntOrNull(16) ?: return hex
            var g = clean.substring(2, 4).toIntOrNull(16) ?: return hex
            var b = clean.substring(4, 6).toIntOrNull(16) ?: return hex
            var alpha = 1.0

            val lumMod = firstChild(colorEl, "lumMod")?.getAttribute("val")?.toDoubleOrNull()?.div(100000.0)
            val lumOff = firstChild(colorEl, "lumOff")?.getAttribute("val")?.toDoubleOrNull()?.div(100000.0)
            val tint = firstChild(colorEl, "tint")?.getAttribute("val")?.toDoubleOrNull()?.div(100000.0)
            val shade = firstChild(colorEl, "shade")?.getAttribute("val")?.toDoubleOrNull()?.div(100000.0)
            val alphaVal = firstChild(colorEl, "alpha")?.getAttribute("val")?.toDoubleOrNull()?.div(100000.0)

            if (tint != null) {
                r = (r * tint + 255.0 * (1.0 - tint)).roundToInt().coerceIn(0, 255)
                g = (g * tint + 255.0 * (1.0 - tint)).roundToInt().coerceIn(0, 255)
                b = (b * tint + 255.0 * (1.0 - tint)).roundToInt().coerceIn(0, 255)
            }
            if (shade != null) {
                r = (r * shade).roundToInt().coerceIn(0, 255)
                g = (g * shade).roundToInt().coerceIn(0, 255)
                b = (b * shade).roundToInt().coerceIn(0, 255)
            }
            if (lumMod != null || lumOff != null) {
                val m = lumMod ?: 1.0
                val o = (lumOff ?: 0.0) * 255.0
                r = (r * m + o).roundToInt().coerceIn(0, 255)
                g = (g * m + o).roundToInt().coerceIn(0, 255)
                b = (b * m + o).roundToInt().coerceIn(0, 255)
            }
            if (alphaVal != null) {
                alpha = alphaVal.coerceIn(0.0, 1.0)
            }

            return if (alpha < 0.99) {
                String.format(Locale.US, "rgba(%d,%d,%d,%.2f)", r, g, b, alpha)
            } else {
                String.format(Locale.US, "#%02X%02X%02X", r, g, b)
            }
        }

        private fun parseGradientCss(gradEl: Element, themeColors: Map<String, String>): String? {
            val gsLst = firstChild(gradEl, "gsLst") ?: return null
            val stops = mutableListOf<Pair<Double, String>>()
            forEachDirectChild(gsLst, "gs") { gs ->
                val pos = (gs.getAttribute("pos").toDoubleOrNull() ?: 0.0) / 1000.0
                val color = resolveColorFromContainer(gs, themeColors)
                if (color != null) stops.add(pos to color)
            }
            if (stops.size < 2) return null
            stops.sortBy { it.first }
            val angEmu = firstChild(gradEl, "lin")?.getAttribute("ang")?.toDoubleOrNull() ?: 5400000.0
            val deg = ((angEmu / 60000.0) + 90.0) % 360.0
            val stopStr = stops.joinToString(", ") { (p, c) -> "$c ${p.roundToInt()}%" }
            return "linear-gradient(${deg.roundToInt()}deg, $stopStr)"
        }

        private fun parseXfrm(xfrm: Element?): RectD? {
            if (xfrm == null) return null
            val off = firstChild(xfrm, "off") ?: return null
            val ext = firstChild(xfrm, "ext") ?: return null
            val x = off.getAttribute("x").toDoubleOrNull() ?: return null
            val y = off.getAttribute("y").toDoubleOrNull() ?: return null
            val cx = ext.getAttribute("cx").toDoubleOrNull() ?: return null
            val cy = ext.getAttribute("cy").toDoubleOrNull() ?: return null
            val rot = (xfrm.getAttribute("rot").toDoubleOrNull() ?: 0.0) / 60000.0
            return RectD(x / EMU_PER_PX, y / EMU_PER_PX, cx / EMU_PER_PX, cy / EMU_PER_PX, rot)
        }

        private fun extractPlaceholderKeys(el: Element): List<String> {
            val ph = firstDescendant(el, "ph") ?: return emptyList()
            val type = ph.getAttribute("type").ifEmpty { "" }
            val idx = ph.getAttribute("idx").ifEmpty { "" }
            val keys = mutableListOf<String>()
            if (idx.isNotEmpty() && type.isNotEmpty()) keys.add("type:$type|idx:$idx")
            if (idx.isNotEmpty()) keys.add("idx:$idx")
            if (type.isNotEmpty()) keys.add("type:$type")
            return keys
        }

        private fun extractPlaceholderType(el: Element): String {
            return firstDescendant(el, "ph")?.getAttribute("type").orEmpty()
        }

        private fun relsPathFor(xmlPath: String): String {
            val dir = parentDirOf(xmlPath)
            val fileName = xmlPath.substringAfterLast('/')
            return "${dir}_rels/$fileName.rels"
        }

        private fun parentDirOf(path: String): String {
            val idx = path.lastIndexOf('/')
            return if (idx >= 0) path.substring(0, idx + 1) else ""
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

        private fun findRelationshipAttr(el: Element, localAttrName: String): String? {
            val attrs = el.attributes
            var fallback: String? = null
            for (i in 0 until attrs.length) {
                val a = attrs.item(i)
                val name = a.localName ?: a.nodeName.substringAfter(':')
                if (name == localAttrName) {
                    val ns = a.namespaceURI.orEmpty()
                    if (ns.contains("relationships") || ns.isNotEmpty() || a.nodeName.contains(':')) {
                        return a.nodeValue
                    }
                    fallback = a.nodeValue
                }
            }
            return fallback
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

        private fun forEachDirectChild(parent: Element, name: String, block: (Element) -> Unit) {
            val nodes = parent.childNodes
            for (i in 0 until nodes.length) {
                val n = nodes.item(i)
                if (n.nodeType == Node.ELEMENT_NODE && localName(n as Element) == name) block(n)
            }
        }

        private fun firstDescendant(parent: Element, name: String): Element? {
            val nodes = parent.childNodes
            for (i in 0 until nodes.length) {
                val n = nodes.item(i)
                if (n.nodeType != Node.ELEMENT_NODE) continue
                val el = n as Element
                if (localName(el) == name) return el
                val found = firstDescendant(el, name)
                if (found != null) return found
            }
            return null
        }

        private fun forEachDescendant(parent: Element, name: String, block: (Element) -> Unit) {
            val nodes = parent.childNodes
            for (i in 0 until nodes.length) {
                val n = nodes.item(i)
                if (n.nodeType != Node.ELEMENT_NODE) continue
                val el = n as Element
                if (localName(el) == name) block(el)
                forEachDescendant(el, name, block)
            }
        }
    }
}
