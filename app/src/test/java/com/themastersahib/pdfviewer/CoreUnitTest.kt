package com.themastersahib.pdfviewer

import android.graphics.Color
import com.themastersahib.pdfviewer.core.CnicLayout
import com.themastersahib.pdfviewer.core.EditableTextBlock
import com.themastersahib.pdfviewer.core.ImageFilters
import com.themastersahib.pdfviewer.core.NormalizedRect
import com.themastersahib.pdfviewer.core.OcrPageResult
import com.themastersahib.pdfviewer.core.OcrWordBox
import com.themastersahib.pdfviewer.core.PaperSize
import com.themastersahib.pdfviewer.core.PdfTextEditor
import com.themastersahib.pdfviewer.core.PdfTextSearch
import com.themastersahib.pdfviewer.core.PointXY
import com.themastersahib.pdfviewer.core.StrokePath
import com.themastersahib.pdfviewer.core.mmToPx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreUnitTest {

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    @Test
    fun paperSizeAndMmToPxConversionIsAccurate() {
        // 25.4 mm = 1 inch -> at 300 DPI, 25.4 mm must be 300 px
        assertEquals(300, mmToPx(25.4f, 300))
        // A4 width (210 mm) at 300 DPI = 2480 px
        assertEquals(2480, mmToPx(PaperSize.A4.wMm, 300))
        assertEquals(3508, mmToPx(PaperSize.A4.hMm, 300))
    }

    @Test
    fun cnicDuplexGeometryIsSymmetricOnLongEdgeFlip() {
        val g = CnicLayout.computeGeometry(copies = 5, dpi = 300, paper = PaperSize.A4)
        // Left margin must equal right margin so flipping along the long edge maps right column onto left column
        val leftMargin = g.leftX
        val rightMargin = g.pageW - (g.rightX + g.cardW)
        assertEquals(leftMargin, rightMargin)
        // All 5 rows must fit within page height with positive top/bottom margins
        assertTrue(g.marginY > 0)
        assertTrue(g.leftX > 0)
        assertTrue(g.rightX > g.leftX + g.cardW)
    }

    @Test
    fun bwPrintFilterSeparatesDarkInkFromLightBackground() {
        val white = argb(245, 245, 245)
        val darkInk = argb(25, 25, 25)
        val input = intArrayOf(white, white, white, darkInk)
        val output = ImageFilters.thresholdPixels(input)
        assertEquals(Color.WHITE, output[0])
        assertEquals(Color.WHITE, output[1])
        assertEquals(Color.WHITE, output[2])
        assertEquals(Color.BLACK, output[3])
    }

    @Test
    fun pdfTextSearchHandlesEmptyNeedlesGracefully() {
        val rects = PdfTextSearch.findMatchRects("Photostat Master", emptyList(), "")
        assertTrue(rects.isEmpty())
    }

    @Test
    fun ocrWordSearchFindsMultiWordMatchesWithBoundingBoxes() {
        val page = OcrPageResult(
            fullText = "Government School Sindh Karachi",
            words = listOf(
                OcrWordBox("Government", NormalizedRect(0.1f, 0.1f, 0.3f, 0.15f)),
                OcrWordBox("School", NormalizedRect(0.32f, 0.1f, 0.48f, 0.15f)),
                OcrWordBox("Sindh", NormalizedRect(0.50f, 0.1f, 0.65f, 0.15f)),
                OcrWordBox("Karachi", NormalizedRect(0.67f, 0.1f, 0.85f, 0.15f))
            )
        )
        val rects = PdfTextSearch.findOcrMatchRects(page, "school sindh")
        assertEquals(2, rects.size)
        assertEquals(0.32f, rects[0].left, 0.001f)
        assertEquals(0.50f, rects[1].left, 0.001f)
    }

    @Test
    fun whitespaceNormalizationAndUrduDetectionWork() {
        assertEquals("Master Sahib PDF", PdfTextSearch.normalizeWhitespace("  Master\u00A0\n  Sahib\tPDF  "))
        assertTrue(PdfTextSearch.containsUrduOrArabic("پاکستان"))
        assertFalse(PdfTextSearch.containsUrduOrArabic("Pakistan 2026"))
    }

    @Test
    fun pdfTextEditorMergesSpansAndHitsTappedBlock() {
        val spans = listOf(
            EditableTextBlock(1, "Master", NormalizedRect(0.10f, 0.20f, 0.22f, 0.24f), 12f),
            EditableTextBlock(2, "Sahib", NormalizedRect(0.23f, 0.20f, 0.34f, 0.24f), 12f),
            EditableTextBlock(3, "Karachi", NormalizedRect(0.10f, 0.40f, 0.25f, 0.44f), 14f)
        )
        val merged = PdfTextEditor.mergeAdjacentSpans(spans)
        assertEquals(2, merged.size)
        assertEquals("Master Sahib", merged[0].originalText)

        val hit = PdfTextEditor.findBlockAtPoint(merged, 0.20f, 0.22f)
        assertEquals("Master Sahib", hit?.originalText)
        assertTrue(PdfTextEditor.isWinAnsiAscii("Hello World 123"))
        assertFalse(PdfTextEditor.isWinAnsiAscii("ماسٹر صاحب"))
    }

    @Test
    fun strokePathModelRetainsCoordinatesAndColor() {
        val stroke = StrokePath(
            points = listOf(PointXY(10f, 20f), PointXY(30f, 40f)),
            r = 255, g = 0, b = 0, width = 6f, alpha = 1f
        )
        assertEquals(2, stroke.points.size)
        assertEquals(255, stroke.r)
    }
}
