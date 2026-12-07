package com.themastersahib.pdfviewer.core

import android.content.Context
import android.net.Uri
import com.themastersahib.pdfviewer.PdfRendererHelper
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/** Normalized bounding box in page fraction coordinates (0f..1f). */
data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

data class PageSearchMatches(
    val pageIndex: Int,
    val rects: List<NormalizedRect>,
    val fromOcr: Boolean = false
)

/**
 * Hybrid PDF Text + OCR Search engine:
 * 1. Extracts embedded text & exact glyph coordinates via PdfBox-Android.
 * 2. Automatically detects image-based / scanned pages (no embedded text layer)
 *    and runs on-device OCR (ML Kit with word bounding boxes for English/Roman Urdu,
 *    and Tesseract Urdu+English when searching Urdu/Arabic script).
 * 3. Caches per-page OCR results in memory so subsequent searches in the same
 *    scanned PDF are near-instant.
 */
object PdfTextSearch {

    private const val MAX_CACHED_PAGES = 150
    private val latinOcrCache = ConcurrentHashMap<String, OcrPageResult>()
    private val urduOcrCache = ConcurrentHashMap<String, String>()

    fun clearCacheForUri(uri: Uri) {
        val prefix = "${uri}#"
        latinOcrCache.keys.removeAll { it.startsWith(prefix) }
        urduOcrCache.keys.removeAll { it.startsWith(prefix) }
    }

    private fun openPdfStream(context: Context, uri: Uri): InputStream? {
        return runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
            ?: if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                runCatching { File(uri.path!!).inputStream() }.getOrNull()
            } else null
    }

    internal fun containsUrduOrArabic(text: String): Boolean =
        text.any { ch ->
            ch in '\u0600'..'\u06FF' ||
                ch in '\u0750'..'\u077F' ||
                ch in '\uFB50'..'\uFDFF' ||
                ch in '\uFE70'..'\uFEFF'
        }

    internal fun normalizeWhitespace(input: String): String =
        input.replace('\u00A0', ' ')
            .replace("\u00AD", "")
            .replace(Regex("\\s+"), " ")
            .trim()

    fun findPages(context: Context, uri: Uri, query: String, password: String = ""): List<Int> =
        search(context, uri, query, password).map { it.pageIndex }

    /** Synchronous text-only search (embedded PDF text layer). */
    fun search(
        context: Context,
        uri: Uri,
        query: String,
        password: String = ""
    ): List<PageSearchMatches> {
        val needle = normalizeWhitespace(query)
        if (needle.isEmpty()) return emptyList()
        val results = mutableListOf<PageSearchMatches>()

        openPdfStream(context, uri)?.use { input ->
            val mem = MemoryUsageSetting.setupTempFileOnly()
            val doc = if (password.isNotEmpty()) PDDocument.load(input, password, mem) else PDDocument.load(input, mem)
            doc.use { pd ->
                for (pageNum in 1..pd.numberOfPages) {
                    val (pageText, positions) = extractPageTextWithPositions(pd, pageNum)
                    val rects = findMatchRects(pageText, positions, needle)
                    if (rects.isNotEmpty() || pageText.contains(needle, ignoreCase = true)) {
                        results.add(PageSearchMatches(pageIndex = pageNum - 1, rects = rects, fromOcr = false))
                    }
                }
            }
        }
        return results
    }

    /**
     * Hybrid search that searches BOTH text-based PDFs and image-based (scanned) PDFs.
     * Automatically falls back to on-device OCR on any page lacking an embedded text layer.
     */
    suspend fun searchHybrid(
        context: Context,
        uri: Uri,
        query: String,
        password: String = "",
        onProgress: (currentPage: Int, totalPages: Int, usingOcr: Boolean) -> Unit = { _, _, _ -> }
    ): List<PageSearchMatches> {
        val needle = normalizeWhitespace(query)
        if (needle.isEmpty()) return emptyList()

        val isUrduQuery = containsUrduOrArabic(needle)
        val results = mutableListOf<PageSearchMatches>()
        val imagePagesToOcr = mutableListOf<Int>()
        var totalPages = 0

        // Pass 1: Fast PdfBox text layer scan across all pages
        runCatching {
            openPdfStream(context, uri)?.use { input ->
                val mem = MemoryUsageSetting.setupTempFileOnly()
                val doc = if (password.isNotEmpty()) PDDocument.load(input, password, mem) else PDDocument.load(input, mem)
                doc.use { pd ->
                    totalPages = pd.numberOfPages
                    for (pageNum in 1..totalPages) {
                        currentCoroutineContext().ensureActive()
                        onProgress(pageNum, totalPages, false)

                        val (pageText, positions) = extractPageTextWithPositions(pd, pageNum)
                        if (pageText.length < 10) {
                            // Likely an image-based / scanned page -> queue for OCR
                            imagePagesToOcr.add(pageNum - 1)
                        } else {
                            val rects = findMatchRects(pageText, positions, needle)
                            if (rects.isNotEmpty() || pageText.contains(needle, ignoreCase = true)) {
                                results.add(
                                    PageSearchMatches(
                                        pageIndex = pageNum - 1,
                                        rects = rects,
                                        fromOcr = false
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }.onFailure {
            // If PdfBox fails (e.g. malformed PDF), fall back to PdfRenderer + OCR for all pages
            runCatching {
                PdfRendererHelper(context.contentResolver, uri).use { renderer ->
                    totalPages = renderer.pageCount
                    for (i in 0 until totalPages) imagePagesToOcr.add(i)
                }
            }
        }

        // Pass 2: On-device OCR for any image-based / scanned pages
        if (imagePagesToOcr.isNotEmpty()) {
            runCatching {
                PdfRendererHelper(context.contentResolver, uri).use { renderer ->
                    val rendererCount = renderer.pageCount
                    if (totalPages == 0) totalPages = rendererCount

                    for (pageIdx in imagePagesToOcr) {
                        currentCoroutineContext().ensureActive()
                        if (pageIdx !in 0 until rendererCount) continue
                        onProgress(pageIdx + 1, totalPages, true)

                        val cacheKey = "${uri}#$pageIdx"

                        if (isUrduQuery) {
                            val ocrText = urduOcrCache[cacheKey] ?: run {
                                val bmp = renderer.renderPage(pageIdx, targetWidthPx = 1200)
                                try {
                                    val recognized = runCatching {
                                        UrduOcr.recognize(context, bmp, "urd+eng")
                                    }.getOrDefault("")
                                    val normalized = normalizeWhitespace(recognized)
                                    if (urduOcrCache.size >= MAX_CACHED_PAGES) urduOcrCache.clear()
                                    urduOcrCache[cacheKey] = normalized
                                    normalized
                                } finally {
                                    bmp.recycle()
                                }
                            }
                            if (ocrText.contains(needle, ignoreCase = true)) {
                                results.add(
                                    PageSearchMatches(
                                        pageIndex = pageIdx,
                                        rects = emptyList(),
                                        fromOcr = true
                                    )
                                )
                            }
                        } else {
                            val ocrPage = latinOcrCache[cacheKey] ?: run {
                                val bmp = renderer.renderPage(pageIdx, targetWidthPx = 1100)
                                try {
                                    val recognized = runCatching {
                                        Ocr.recognizeDetailed(bmp)
                                    }.getOrDefault(OcrPageResult("", emptyList()))
                                    if (latinOcrCache.size >= MAX_CACHED_PAGES) latinOcrCache.clear()
                                    latinOcrCache[cacheKey] = recognized
                                    recognized
                                } finally {
                                    bmp.recycle()
                                }
                            }
                            val rects = findOcrMatchRects(ocrPage, needle)
                            val normalizedFull = normalizeWhitespace(ocrPage.fullText)
                            if (rects.isNotEmpty() || normalizedFull.contains(needle, ignoreCase = true)) {
                                results.add(
                                    PageSearchMatches(
                                        pageIndex = pageIdx,
                                        rects = rects,
                                        fromOcr = true
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }

        return results.sortedBy { it.pageIndex }
    }

    private fun extractPageTextWithPositions(
        pd: PDDocument,
        pageNum: Int
    ): Pair<String, List<TextPosition?>> {
        val chars = mutableListOf<Char>()
        val positions = mutableListOf<TextPosition?>()

        val stripper = object : PDFTextStripper() {
            override fun writeString(text: String?, textPositions: MutableList<TextPosition>?) {
                if (text.isNullOrEmpty() && textPositions.isNullOrEmpty()) return

                if (!textPositions.isNullOrEmpty()) {
                    for (tp in textPositions) {
                        val u = tp.unicode ?: continue
                        for (ch in u) {
                            if (ch == '\u00AD') continue // skip soft hyphen
                            val normalizedChar = if (ch.isWhitespace() || ch == '\u00A0') ' ' else ch
                            if (normalizedChar == ' ' && (chars.isEmpty() || chars.last() == ' ')) continue
                            chars.add(normalizedChar)
                            positions.add(if (normalizedChar == ' ') null else tp)
                        }
                    }
                } else if (!text.isNullOrEmpty()) {
                    for (ch in text) {
                        if (ch == '\u00AD') continue
                        val normalizedChar = if (ch.isWhitespace() || ch == '\u00A0') ' ' else ch
                        if (normalizedChar == ' ' && (chars.isEmpty() || chars.last() == ' ')) continue
                        chars.add(normalizedChar)
                        positions.add(null)
                    }
                }

                if (chars.isNotEmpty() && chars.last() != ' ') {
                    chars.add(' ')
                    positions.add(null)
                }
            }
        }.apply {
            sortByPosition = true
            startPage = pageNum
            endPage = pageNum
        }

        runCatching { stripper.getText(pd) }
        while (chars.isNotEmpty() && chars.last() == ' ') {
            chars.removeAt(chars.lastIndex)
            positions.removeAt(positions.lastIndex)
        }
        return String(chars.toCharArray()) to positions
    }

    internal fun findOcrMatchRects(
        ocrPage: OcrPageResult,
        needle: String
    ): List<NormalizedRect> {
        if (needle.isEmpty() || ocrPage.words.isEmpty()) return emptyList()
        // Build a single-space joined string keeping a char -> OcrWordBox map
        val sb = StringBuilder()
        val charToWord = mutableListOf<OcrWordBox?>()
        for (w in ocrPage.words) {
            val clean = normalizeWhitespace(w.text)
            if (clean.isEmpty()) continue
            if (sb.isNotEmpty()) {
                sb.append(' ')
                charToWord.add(null)
            }
            for (ch in clean) {
                sb.append(ch)
                charToWord.add(w)
            }
        }
        val joined = sb.toString()
        val rects = mutableListOf<NormalizedRect>()
        var idx = joined.indexOf(needle, startIndex = 0, ignoreCase = true)
        while (idx >= 0) {
            val end = (idx + needle.length).coerceAtMost(charToWord.size)
            val matchedWords = charToWord.subList(idx, end).filterNotNull().distinct()
            for (mw in matchedWords) {
                rects.add(mw.rect)
            }
            idx = joined.indexOf(needle, startIndex = idx + 1, ignoreCase = true)
        }
        return rects
    }

    internal fun findMatchRects(
        pageText: String,
        positions: List<TextPosition?>,
        needle: String
    ): List<NormalizedRect> {
        if (needle.isEmpty() || pageText.isEmpty()) return emptyList()
        val rects = mutableListOf<NormalizedRect>()
        var idx = pageText.indexOf(needle, startIndex = 0, ignoreCase = true)
        while (idx >= 0) {
            val end = (idx + needle.length).coerceAtMost(positions.size)
            val slice = positions.subList(idx, end).filterNotNull()
            if (slice.isNotEmpty()) {
                // Group glyphs by line (similar Y coordinate) so multi-line matches produce clean boxes
                val lines = mutableListOf<MutableList<TextPosition>>()
                for (tp in slice) {
                    val lastLine = lines.lastOrNull()
                    if (lastLine == null || abs(lastLine.first().yDirAdj - tp.yDirAdj) > tp.heightDir * 1.2f) {
                        lines.add(mutableListOf(tp))
                    } else {
                        lastLine.add(tp)
                    }
                }
                for (line in lines) {
                    val pw = line.first().pageWidth.takeIf { it > 0f } ?: continue
                    val ph = line.first().pageHeight.takeIf { it > 0f } ?: continue
                    var minX = Float.MAX_VALUE
                    var minY = Float.MAX_VALUE
                    var maxX = -Float.MAX_VALUE
                    var maxY = -Float.MAX_VALUE
                    for (tp in line) {
                        val l = tp.xDirAdj
                        val r = tp.xDirAdj + tp.widthDirAdj
                        val b = tp.yDirAdj
                        val t = tp.yDirAdj - tp.heightDir.coerceAtLeast(4f) * 1.15f
                        if (l < minX) minX = l
                        if (r > maxX) maxX = r
                        if (t < minY) minY = t
                        if (b > maxY) maxY = b
                    }
                    rects.add(
                        NormalizedRect(
                            left = (minX / pw).coerceIn(0f, 1f),
                            top = (minY / ph).coerceIn(0f, 1f),
                            right = (maxX / pw).coerceIn(0f, 1f),
                            bottom = (maxY / ph).coerceIn(0f, 1f)
                        )
                    )
                }
            }
            idx = pageText.indexOf(needle, startIndex = idx + 1, ignoreCase = true)
        }
        return rects
    }
}
