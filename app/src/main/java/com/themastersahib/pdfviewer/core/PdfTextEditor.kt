package com.themastersahib.pdfviewer.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.File
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A detected selectable text span/line on a text-based PDF page. */
data class EditableTextBlock(
    val id: Int,
    val originalText: String,
    val rect: NormalizedRect,
    val fontSizePt: Float
)

/** A pending user edit on a PDF page: change text, delete text, or add new text. */
data class PdfTextEditAction(
    val id: Int,
    val pageIndex: Int,
    val originalRect: NormalizedRect?, // non-null when replacing or deleting existing text
    val newText: String,               // empty when deleting
    val normX: Float,                  // placement X (0f..1f)
    val normY: Float,                  // placement top Y (0f..1f)
    val fontSizePt: Float = 12f,
    val colorRgb: Int = 0x000000,      // 0xRRGGBB
    val isDeleted: Boolean = false,
    val isBold: Boolean = false,
    val whiteBackground: Boolean = false
)

/**
 * Interactive PDF Text Editor backed by PdfBox-Android:
 * - Extracts clickable text spans with normalized bounding boxes & font sizes from text-based PDFs.
 * - Applies delete, modify/replace, and add-new-text operations onto the PDF cleanly.
 * - Uses native vector PDF text for ASCII/English and high-DPI HarfBuzz-shaped transparent PNGs
 *   for Urdu/Unicode text so both English and Urdu edits render crisply.
 */
object PdfTextEditor {

    private fun openPdfStream(context: Context, uri: Uri): InputStream? {
        return runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
            ?: if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                runCatching { File(uri.path!!).inputStream() }.getOrNull()
            } else null
    }

    /**
     * Extract clickable text blocks on [pageIndex] (0-based) for text-based PDFs.
     * Returns an empty list if the page has no embedded text layer (e.g., scanned image PDF).
     */
    fun extractEditableBlocks(
        context: Context,
        uri: Uri,
        pageIndex: Int,
        password: String = ""
    ): List<EditableTextBlock> {
        val rawSpans = mutableListOf<EditableTextBlock>()
        var nextId = 1

        openPdfStream(context, uri)?.use { input ->
            val mem = MemoryUsageSetting.setupTempFileOnly()
            val doc = if (password.isNotEmpty()) PDDocument.load(input, password, mem) else PDDocument.load(input, mem)
            doc.use { pd ->
                if (pageIndex !in 0 until pd.numberOfPages) return emptyList()

                val stripper = object : PDFTextStripper() {
                    override fun writeString(text: String?, textPositions: MutableList<TextPosition>?) {
                        if (textPositions.isNullOrEmpty()) return

                        // Split into sub-groups if there is a wide horizontal gap (e.g., separate table columns)
                        val groups = mutableListOf<MutableList<TextPosition>>()
                        for (tp in textPositions) {
                            val u = tp.unicode ?: continue
                            if (u.isEmpty()) continue
                            val lastGroup = groups.lastOrNull()
                            if (lastGroup == null) {
                                groups.add(mutableListOf(tp))
                            } else {
                                val prev = lastGroup.last()
                                val sameLine = abs(prev.yDirAdj - tp.yDirAdj) <= max(prev.heightDir, tp.heightDir).coerceAtLeast(4f) * 1.1f
                                val gap = tp.xDirAdj - (prev.xDirAdj + prev.widthDirAdj)
                                val maxWordGap = prev.widthOfSpace.takeIf { it > 0f }?.times(3.5f)
                                    ?: (prev.heightDir.coerceAtLeast(6f) * 2.2f)
                                if (sameLine && gap <= maxWordGap && gap >= -prev.heightDir) {
                                    lastGroup.add(tp)
                                } else {
                                    groups.add(mutableListOf(tp))
                                }
                            }
                        }

                        for (group in groups) {
                            val cleanText = group.joinToString("") { it.unicode ?: "" }.trim()
                            if (cleanText.isEmpty()) continue

                            val pw = group.first().pageWidth.takeIf { it > 0f } ?: continue
                            val ph = group.first().pageHeight.takeIf { it > 0f } ?: continue

                            var minX = Float.MAX_VALUE
                            var minY = Float.MAX_VALUE
                            var maxX = -Float.MAX_VALUE
                            var maxY = -Float.MAX_VALUE
                            var fontSum = 0f
                            var fontCount = 0

                            for (tp in group) {
                                val l = tp.xDirAdj
                                val r = tp.xDirAdj + tp.widthDirAdj
                                val h = tp.heightDir.coerceAtLeast(5f)
                                val b = tp.yDirAdj + h * 0.22f
                                val t = tp.yDirAdj - h * 1.12f
                                if (l < minX) minX = l
                                if (r > maxX) maxX = r
                                if (t < minY) minY = t
                                if (b > maxY) maxY = b

                                val fs = tp.fontSizeInPt.takeIf { it in 4f..72f } ?: (h * 1.35f)
                                fontSum += fs
                                fontCount++
                            }

                            val padX = 2f
                            val padY = 1.5f
                            val rect = NormalizedRect(
                                left = ((minX - padX) / pw).coerceIn(0f, 1f),
                                top = ((minY - padY) / ph).coerceIn(0f, 1f),
                                right = ((maxX + padX) / pw).coerceIn(0f, 1f),
                                bottom = ((maxY + padY) / ph).coerceIn(0f, 1f)
                            )
                            val avgFont = if (fontCount > 0) (fontSum / fontCount).coerceIn(7f, 42f) else 12f

                            rawSpans.add(
                                EditableTextBlock(
                                    id = nextId++,
                                    originalText = cleanText,
                                    rect = rect,
                                    fontSizePt = avgFont
                                )
                            )
                        }
                    }
                }.apply {
                    sortByPosition = true
                    startPage = pageIndex + 1
                    endPage = pageIndex + 1
                }

                runCatching { stripper.getText(pd) }
            }
        }

        return mergeAdjacentSpans(rawSpans)
    }

    /**
     * Merge tiny fragmented PDF spans on the same horizontal line (e.g. kerning splits)
     * into smooth, easy-to-tap text boxes.
     */
    internal fun mergeAdjacentSpans(spans: List<EditableTextBlock>): List<EditableTextBlock> {
        if (spans.size <= 1) return spans
        val sorted = spans.sortedWith(compareBy<EditableTextBlock> { it.rect.top }.thenBy { it.rect.left })
        val merged = mutableListOf<EditableTextBlock>()
        var nextId = 1

        for (span in sorted) {
            val prev = merged.lastOrNull()
            if (prev != null) {
                val prevCenterY = (prev.rect.top + prev.rect.bottom) * 0.5f
                val curCenterY = (span.rect.top + span.rect.bottom) * 0.5f
                val avgHeight = ((prev.rect.bottom - prev.rect.top) + (span.rect.bottom - span.rect.top)) * 0.5f
                val sameLine = abs(prevCenterY - curCenterY) <= avgHeight * 0.55f
                val horizGap = span.rect.left - prev.rect.right
                if (sameLine && horizGap in -0.015f..0.032f) {
                    val joiner = if (horizGap > 0.004f && !prev.originalText.endsWith(" ") && !span.originalText.startsWith(" ")) " " else ""
                    merged[merged.lastIndex] = EditableTextBlock(
                        id = prev.id,
                        originalText = prev.originalText + joiner + span.originalText,
                        rect = NormalizedRect(
                            left = min(prev.rect.left, span.rect.left),
                            top = min(prev.rect.top, span.rect.top),
                            right = max(prev.rect.right, span.rect.right),
                            bottom = max(prev.rect.bottom, span.rect.bottom)
                        ),
                        fontSizePt = (prev.fontSizePt + span.fontSizePt) * 0.5f
                    )
                    continue
                }
            }
            merged.add(span.copy(id = nextId++))
        }
        return merged
    }

    /**
     * Find the text block hit by a normalized tap coordinate (normX, normY in 0f..1f),
     * with a slight touch-friendly margin.
     */
    internal fun findBlockAtPoint(
        blocks: List<EditableTextBlock>,
        normX: Float,
        normY: Float,
        padding: Float = 0.012f
    ): EditableTextBlock? {
        // Exact hit first
        blocks.firstOrNull { b ->
            normX in b.rect.left..b.rect.right && normY in b.rect.top..b.rect.bottom
        }?.let { return it }

        // Touch-padded hit second
        return blocks.firstOrNull { b ->
            normX in (b.rect.left - padding)..(b.rect.right + padding) &&
                normY in (b.rect.top - padding)..(b.rect.bottom + padding)
        }
    }

    internal fun isWinAnsiAscii(text: String): Boolean =
        text.all { it.code in 0x20..0x7E || it == '\n' || it == '\r' }

    /**
     * Apply a batch of delete / replace / add-new text edits onto the PDF and save to a temp file.
     */
    fun applyEditsToPdf(
        context: Context,
        uri: Uri,
        edits: List<PdfTextEditAction>,
        password: String = ""
    ): File {
        val outFile = File(context.cacheDir, "text_edited_${System.currentTimeMillis()}.pdf")
        openPdfStream(context, uri)!!.use { input ->
            val mem = MemoryUsageSetting.setupTempFileOnly()
            val doc = if (password.isNotEmpty()) PDDocument.load(input, password, mem) else PDDocument.load(input, mem)
            doc.use { pd ->
                val byPage = edits.groupBy { it.pageIndex }
                for ((pageIdx, pageEdits) in byPage) {
                    if (pageIdx !in 0 until pd.numberOfPages) continue
                    val pdPage = pd.getPage(pageIdx)
                    val box = pdPage.mediaBox

                    PDPageContentStream(pd, pdPage, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
                        val opaque = PDExtendedGraphicsState().apply {
                            strokingAlphaConstant = 1f
                            nonStrokingAlphaConstant = 1f
                        }
                        cs.setGraphicsStateParameters(opaque)

                        // Step 1: Cover original text rectangles with clean solid white (delete or replace)
                        for (edit in pageEdits) {
                            val orig = edit.originalRect ?: continue
                            val rx = (orig.left * box.width - 1.5f).coerceAtLeast(0f)
                            val rw = ((orig.right - orig.left) * box.width + 3f).coerceAtLeast(4f)
                            val rh = ((orig.bottom - orig.top) * box.height + 2.5f).coerceAtLeast(6f)
                            val ry = (box.height - orig.bottom * box.height - 1f).coerceAtLeast(0f)

                            cs.setNonStrokingColor(1f, 1f, 1f)
                            cs.addRect(rx, ry, rw, rh)
                            cs.fill()
                        }

                        // Step 2: Draw new / replacement text
                        for (edit in pageEdits) {
                            if (edit.isDeleted || edit.newText.isBlank()) continue
                            val r = ((edit.colorRgb shr 16) and 0xFF) / 255f
                            val g = ((edit.colorRgb shr 8) and 0xFF) / 255f
                            val b = (edit.colorRgb and 0xFF) / 255f
                            val fs = edit.fontSizePt.coerceIn(7f, 48f)

                            if (isWinAnsiAscii(edit.newText)) {
                                val pdfFont = if (edit.isBold) PDType1Font.HELVETICA_BOLD else PDType1Font.HELVETICA
                                val lines = edit.newText.split('\n')
                                val startX = (edit.normX * box.width).coerceIn(6f, (box.width - 20f).coerceAtLeast(6f))
                                var baselineY = (box.height - edit.normY * box.height - fs * 0.85f)
                                    .coerceIn(10f, (box.height - 10f).coerceAtLeast(10f))

                                if (edit.whiteBackground && edit.originalRect == null) {
                                    val maxLineW = lines.maxOfOrNull { ln ->
                                        runCatching { pdfFont.getStringWidth(ln.replace("\r", "")) / 1000f * fs }
                                            .getOrDefault(ln.length * fs * 0.55f)
                                    }?.coerceAtLeast(16f) ?: 16f
                                    val totalH = fs * 1.25f * lines.size + 4f
                                    val bgY = (box.height - edit.normY * box.height - totalH).coerceAtLeast(0f)
                                    cs.setNonStrokingColor(1f, 1f, 1f)
                                    cs.addRect((startX - 3f).coerceAtLeast(0f), bgY, maxLineW + 6f, totalH)
                                    cs.fill()
                                }

                                cs.setNonStrokingColor(r, g, b)
                                for (line in lines) {
                                    val cleanLine = line.replace("\r", "")
                                    if (cleanLine.isNotEmpty()) {
                                        cs.beginText()
                                        cs.setFont(pdfFont, fs)
                                        cs.newLineAtOffset(startX, baselineY)
                                        cs.showText(cleanLine)
                                        cs.endText()
                                    }
                                    baselineY -= fs * 1.25f
                                }
                            } else {
                                // Urdu / Unicode text: render crisp high-DPI transparent bitmap & embed losslessly
                                val scale = 3.5f
                                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                    color = (0xFF shl 24) or (edit.colorRgb and 0xFFFFFF)
                                    textSize = fs * scale
                                    typeface = if (edit.isBold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                                }
                                val lines = edit.newText.split('\n')
                                val fm = paint.fontMetrics
                                val lineH = (fm.descent - fm.ascent).coerceAtLeast(fs * scale)
                                val maxW = lines.maxOfOrNull { paint.measureText(it) }?.coerceAtLeast(16f) ?: 16f
                                val bmpW = (maxW + 16f).roundToInt().coerceAtMost(2400)
                                val bmpH = (lineH * lines.size + 12f).roundToInt().coerceAtMost(1200)

                                val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
                                val canvas = Canvas(bmp)
                                if (edit.whiteBackground && edit.originalRect == null) {
                                    canvas.drawColor(android.graphics.Color.WHITE)
                                }
                                var cy = -fm.ascent + 4f
                                for (line in lines) {
                                    canvas.drawText(line, 4f, cy, paint)
                                    cy += lineH
                                }
                                try {
                                    val pdImg = LosslessFactory.createFromImage(pd, bmp)
                                    val imgWpt = bmpW / scale
                                    val imgHpt = bmpH / scale
                                    val px = (edit.normX * box.width).coerceIn(4f, (box.width - 12f).coerceAtLeast(4f))
                                    val py = (box.height - edit.normY * box.height - imgHpt).coerceIn(4f, (box.height - 8f).coerceAtLeast(4f))
                                    cs.drawImage(pdImg, px, py, imgWpt, imgHpt)
                                } finally {
                                    bmp.recycle()
                                }
                            }
                        }
                    }
                }
                pd.save(outFile)
            }
        }
        return outFile
    }
}
