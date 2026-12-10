package com.fersaiyan.cyanbridge.codecapture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt

/**
 * On-device OCR (ML Kit Text Recognition v2, bundled Latin model — offline, free) for code screens,
 * plus the downscale/crop used when a frame must go to Claude as an image.
 */
object CodeOcr {
    data class Result(
        val text: String,
        /** Mean line confidence 0..1 (ML Kit v2); -1 when unavailable. */
        val confidence: Float,
        val lineCount: Int,
        /** Union of text line boxes in original-image pixels (null when no text). */
        val textBounds: Rect?,
        val imageWidth: Int,
        val imageHeight: Int,
    )

    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    /** Blocking; call from a background thread. */
    fun recognize(file: File): Result? {
        val bmp = decodeBounded(file, 2400) ?: return null
        val scale = boundsScale(file, bmp)
        try {
            val text = Tasks.await(recognizer.process(InputImage.fromBitmap(bmp, 0)))
            data class L(val s: String, val box: Rect, val conf: Float)
            val lines = text.textBlocks.flatMap { b -> b.lines }.mapNotNull { l ->
                val box = l.boundingBox ?: return@mapNotNull null
                L(l.text, box, runCatching { l.confidence }.getOrDefault(-1f))
            }
            if (lines.isEmpty()) return Result("", 0f, 0, null, bmp.width * scale, bmp.height * scale)
            // Character width estimate → indentation; row grouping by vertical overlap.
            val charW = lines.map { it.box.width().toFloat() / it.s.length.coerceAtLeast(1) }.sorted()[lines.size / 2]
                .coerceAtLeast(1f)
            val minLeft = lines.minOf { it.box.left }
            val rows = mutableListOf<MutableList<L>>()
            lines.sortedBy { it.box.centerY() }.forEach { l ->
                val row = rows.lastOrNull()
                if (row != null && kotlin.math.abs(row[0].box.centerY() - l.box.centerY()) < row[0].box.height() * 0.5f) row.add(l)
                else rows.add(mutableListOf(l))
            }
            val out = rows.joinToString("\n") { row ->
                val sorted = row.sortedBy { it.box.left }
                val indent = ((sorted[0].box.left - minLeft) / charW).roundToInt().coerceIn(0, 80)
                " ".repeat(indent) + sorted.joinToString(" ") { it.s }
            }
            val confs = lines.map { it.conf }.filter { it >= 0f }
            val bounds = Rect(lines[0].box).apply { lines.forEach { union(it.box) } }
            val scaled = Rect(bounds.left * scale, bounds.top * scale, bounds.right * scale, bounds.bottom * scale)
            return Result(
                out,
                if (confs.isEmpty()) -1f else confs.average().toFloat(),
                rows.size,
                scaled,
                bmp.width * scale,
                bmp.height * scale,
            )
        } finally {
            bmp.recycle()
        }
    }

    /**
     * Crops to the text area (+margin) when known and downscales so the long side ≤ [maxSide];
     * writes a JPEG to cacheDir and returns it (caller deletes).
     */
    fun prepareForUpload(app: Context, file: File, crop: Rect?, maxSide: Int = 1280, quality: Int = 80): File {
        val src = decodeBounded(file, maxSide * 2) ?: return file
        val scale = boundsScale(file, src)
        var bmp = src
        if (crop != null) {
            val m = (maxOf(crop.width(), crop.height()) * 0.04f).toInt() + 8
            val r = Rect(
                ((crop.left - m) / scale).coerceAtLeast(0),
                ((crop.top - m) / scale).coerceAtLeast(0),
                ((crop.right + m) / scale).coerceAtMost(src.width),
                ((crop.bottom + m) / scale).coerceAtMost(src.height),
            )
            if (r.width() > 32 && r.height() > 32 && (r.width() < src.width || r.height() < src.height)) {
                bmp = Bitmap.createBitmap(src, r.left, r.top, r.width(), r.height())
            }
        }
        val long = maxOf(bmp.width, bmp.height)
        if (long > maxSide) {
            val f = maxSide.toFloat() / long
            val scaled = Bitmap.createScaledBitmap(bmp, (bmp.width * f).toInt(), (bmp.height * f).toInt(), true)
            if (bmp !== src) bmp.recycle()
            bmp = scaled
        }
        val out = File(app.cacheDir, "cc_upload_${System.nanoTime()}.jpg")
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
        if (bmp !== src) bmp.recycle()
        src.recycle()
        return out
    }

    private fun decodeBounded(file: File, maxSide: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, o)
        if (o.outWidth <= 0) return null
        var s = 1
        while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= maxSide) s *= 2
        return BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = s })
    }

    private fun boundsScale(file: File, decoded: Bitmap): Int {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, o)
        return (o.outWidth / decoded.width.coerceAtLeast(1)).coerceAtLeast(1)
    }
}
