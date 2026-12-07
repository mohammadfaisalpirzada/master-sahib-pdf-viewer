package com.themastersahib.pdfviewer.core

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/** A recognized OCR word/element with normalized (0f..1f) page coordinates. */
data class OcrWordBox(
    val text: String,
    val rect: NormalizedRect
)

/** Full OCR result for a single rendered PDF page. */
data class OcrPageResult(
    val fullText: String,
    val words: List<OcrWordBox>
)

/**
 * On-device OCR via ML Kit Text Recognition (Latin script — covers English &
 * Roman Urdu). Free, no network.
 */
object Ocr {
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    /** Recognize raw ML Kit Text object (includes line & word bounding boxes). */
    suspend fun recognizeRaw(bitmap: Bitmap): Text = suspendCancellableCoroutine { cont ->
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { cont.resume(it) }
            .addOnFailureListener { cont.resumeWithException(it) }
    }

    /** Recognize text in a single bitmap. */
    suspend fun recognize(bitmap: Bitmap): String = recognizeRaw(bitmap).text

    /**
     * Recognize text and normalized word bounding boxes (0f..1f) for a rendered page
     * so scanned/image-based PDFs support both text search and exact word highlighting.
     */
    suspend fun recognizeDetailed(bitmap: Bitmap): OcrPageResult {
        val w = bitmap.width.toFloat().coerceAtLeast(1f)
        val h = bitmap.height.toFloat().coerceAtLeast(1f)
        val result = recognizeRaw(bitmap)
        val words = mutableListOf<OcrWordBox>()
        val sb = StringBuilder()

        for (block in result.textBlocks) {
            for (line in block.lines) {
                for (element in line.elements) {
                    val t = element.text.trim()
                    if (t.isEmpty()) continue
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(t)
                    val box = element.boundingBox
                    if (box != null) {
                        words.add(
                            OcrWordBox(
                                text = t,
                                rect = NormalizedRect(
                                    left = (box.left / w).coerceIn(0f, 1f),
                                    top = (box.top / h).coerceIn(0f, 1f),
                                    right = (box.right / w).coerceIn(0f, 1f),
                                    bottom = (box.bottom / h).coerceIn(0f, 1f)
                                )
                            )
                        )
                    }
                }
            }
        }
        return OcrPageResult(
            fullText = if (sb.isNotEmpty()) sb.toString() else result.text,
            words = words
        )
    }

    /** Recognize across several pages, labelled per page. */
    suspend fun recognizePages(pages: List<Bitmap>): String {
        val sb = StringBuilder()
        pages.forEachIndexed { i, b ->
            if (i > 0) sb.append("\n\n")
            sb.append("--- Page ${i + 1} ---\n")
            sb.append(recognize(b))
        }
        return sb.toString().trim()
    }
}
