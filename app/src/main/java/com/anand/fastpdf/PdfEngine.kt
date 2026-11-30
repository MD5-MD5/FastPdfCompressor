package com.anand.fastpdf

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min

enum class CompressionMode(val label: String, val defaultQuality: Int, val defaultScale: Float) {
    FAST_LIGHT("Fast Light", 85, 0.90f),
    BALANCED("Balanced", 72, 0.72f),
    EXTREME("Extreme", 48, 0.50f),
    TARGET_KB("Target KB", 75, 0.75f)
}

data class CompressRequest(
    val sourceUri: Uri,
    val displayName: String,
    val mode: CompressionMode = CompressionMode.BALANCED,
    val quality: Int = 72,
    val scale: Float = 0.72f,
    val grayscale: Boolean = false,
    val targetSizeKb: Int? = null,
    val startPage: Int? = null,
    val endPage: Int? = null
)

data class CompressResult(
    val sourceName: String,
    val outputFile: File,
    val originalBytes: Long,
    val compressedBytes: Long,
    val elapsedMs: Long
) {
    val savedPercent: Int
        get() = if (originalBytes > 0) {
            (((originalBytes - compressedBytes).toDouble() / originalBytes) * 100)
                .toInt().coerceIn(0, 99)
        } else 0
}

private data class RenderedPageBlob(
    val order: Int,
    val pageWidth: Int,
    val pageHeight: Int,
    val jpegBytes: ByteArray
)

object PdfEngine {

    suspend fun compress(
        context: Context,
        request: CompressRequest,
        onProgress: (Float, String) -> Unit = { _, _ -> }
    ): CompressResult = withContext(Dispatchers.Default) {
        val startTime = System.currentTimeMillis()
        val originalBytes = queryFileSize(context, request.sourceUri)

        if (request.mode == CompressionMode.TARGET_KB && (request.targetSizeKb ?: 0) > 0) {
            return@withContext compressToTargetKb(context, request, originalBytes, startTime, onProgress)
        }

        val outFile = renderPassToTempFile(
            context = context,
            sourceUri = request.sourceUri,
            quality = request.quality,
            scale = request.scale,
            grayscale = request.grayscale,
            startPage = request.startPage,
            endPage = request.endPage,
            onProgress = onProgress
        )

        CompressResult(
            sourceName = request.displayName,
            outputFile = outFile,
            originalBytes = originalBytes,
            compressedBytes = outFile.length(),
            elapsedMs = System.currentTimeMillis() - startTime
        )
    }

    private suspend fun compressToTargetKb(
        context: Context,
        request: CompressRequest,
        originalBytes: Long,
        startTime: Long,
        onProgress: (Float, String) -> Unit
    ): CompressResult {
        val targetBytes = (request.targetSizeKb ?: 500) * 1024L
        var lowQuality = 25
        var highQuality = 88
        var scale = request.scale.coerceIn(0.30f, 1.0f)
        var bestFile: File? = null

        repeat(4) { attempt ->
            val midQuality = (lowQuality + highQuality) / 2
            onProgress(
                (attempt + 1) / 4f,
                "Tuning size (pass ${attempt + 1}/4, Q=$midQuality, scale=${"%.2f".format(scale)})"
            )
            val candidate = renderPassToTempFile(
                context = context,
                sourceUri = request.sourceUri,
                quality = midQuality,
                scale = scale,
                grayscale = request.grayscale,
                startPage = request.startPage,
                endPage = request.endPage
            )
            bestFile?.delete()
            bestFile = candidate

            if (candidate.length() > targetBytes) {
                highQuality = midQuality - 1
                if (attempt >= 1) {
                    scale = max(0.30f, scale * 0.82f)
                }
            } else {
                lowQuality = midQuality + 1
            }
        }

        val finalFile = bestFile ?: renderPassToTempFile(
            context = context,
            sourceUri = request.sourceUri,
            quality = 50,
            scale = 0.50f,
            grayscale = request.grayscale,
            startPage = request.startPage,
            endPage = request.endPage
        )

        return CompressResult(
            sourceName = request.displayName,
            outputFile = finalFile,
            originalBytes = originalBytes,
            compressedBytes = finalFile.length(),
            elapsedMs = System.currentTimeMillis() - startTime
        )
    }

    private suspend fun renderPassToTempFile(
        context: Context,
        sourceUri: Uri,
        quality: Int,
        scale: Float,
        grayscale: Boolean,
        startPage: Int?,
        endPage: Int?,
        onProgress: (Float, String) -> Unit = { _, _ -> }
    ): File = withContext(Dispatchers.IO) {
        val pfd = context.contentResolver.openFileDescriptor(sourceUri, "r")
            ?: error("Could not open selected PDF")

        val blobs = mutableListOf<RenderedPageBlob>()
        pfd.use { descriptor ->
            PdfRenderer(descriptor).use { renderer ->
                val pageCount = renderer.pageCount
                val firstIdx = max(0, (startPage ?: 1) - 1)
                val lastIdx = min(pageCount - 1, (endPage ?: pageCount) - 1)
                val indices = if (firstIdx <= lastIdx) (firstIdx..lastIdx).toList() else (0 until pageCount).toList()

                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                if (grayscale) {
                    paint.colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
                }

                val chunkSize = 3
                indices.chunked(chunkSize).forEachIndexed { chunkIdx, chunk ->
                    val renderedBatch = chunk.map { idx ->
                        renderer.openPage(idx).use { page ->
                            val w = max(1, (page.width * scale).toInt())
                            val h = max(1, (page.height * scale).toInt())
                            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                            val canvas = Canvas(bmp)
                            canvas.drawColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                            Triple(idx, page.width to page.height, bmp)
                        }
                    }

                    val encodedBatch = withContext(Dispatchers.Default) {
                        renderedBatch.map { (idx, dims, bmp) ->
                            async {
                                val stream = ByteArrayOutputStream(64 * 1024)
                                val workingBmp = if (grayscale) {
                                    val gray = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
                                    Canvas(gray).drawBitmap(bmp, 0f, 0f, paint)
                                    bmp.recycle()
                                    gray
                                } else {
                                    bmp
                                }
                                workingBmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(15, 100), stream)
                                workingBmp.recycle()
                                RenderedPageBlob(idx, dims.first, dims.second, stream.toByteArray())
                            }
                        }.awaitAll()
                    }

                    blobs.addAll(encodedBatch)
                    val doneCount = min(indices.size, (chunkIdx + 1) * chunkSize)
                    onProgress(doneCount.toFloat() / max(1, indices.size), "Processed $doneCount / ${indices.size} pages")
                }
            }
        }

        val sortedBlobs = blobs.sortedBy { it.order }
        val outPdf = PdfDocument()
        sortedBlobs.forEachIndexed { i, blob ->
            val pageInfo = PdfDocument.PageInfo.Builder(blob.pageWidth, blob.pageHeight, i + 1).create()
            val outPage = outPdf.startPage(pageInfo)
            val decoded = BitmapFactory.decodeByteArray(blob.jpegBytes, 0, blob.jpegBytes.size)
            outPage.canvas.save()
            outPage.canvas.scale(
                blob.pageWidth.toFloat() / max(1, decoded.width),
                blob.pageHeight.toFloat() / max(1, decoded.height)
            )
            outPage.canvas.drawBitmap(decoded, 0f, 0f, null)
            outPage.canvas.restore()
            decoded.recycle()
            outPdf.finishPage(outPage)
        }

        val outFile = File(context.cacheDir, "fastpdf_${System.currentTimeMillis()}.pdf")
        FileOutputStream(outFile).use { fos -> outPdf.writeTo(fos) }
        outPdf.close()
        outFile
    }

    fun saveToDownloads(context: Context, sourceFile: File, desiredName: String): Uri? {
        val cleanName = if (desiredName.endsWith(".pdf", ignoreCase = true)) {
            desiredName.dropLast(4) + "_compressed.pdf"
        } else {
            "${desiredName}_compressed.pdf"
        }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, cleanName)
            put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/FastPDF")
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        resolver.openOutputStream(uri)?.use { out ->
            sourceFile.inputStream().use { input -> input.copyTo(out, bufferSize = 64 * 1024) }
        }
        return uri
    }

    private fun queryFileSize(context: Context, uri: Uri): Long {
        return context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
            ?: context.contentResolver.openInputStream(uri)?.use { it.available().toLong() }
            ?: 0L
    }
}
