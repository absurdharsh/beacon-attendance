package com.beamsync.attendance.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

object IdErpExtractor {
    private val ERP_REGEX = Regex("""\b\d{4}[A-Z]{2,4}\d{3}\b""")
    private const val MAX_PDF_PAGES = 5
    private const val MAX_IMAGE_DIM = 2048
    private const val OCR_TIMEOUT_SECONDS = 15L

    suspend fun extractErpFromUri(context: Context, uri: Uri): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val mimeType = context.contentResolver.getType(uri)
                val isPdf = mimeType == "application/pdf" ||
                    uri.toString().lowercase().endsWith(".pdf")

                if (isPdf) {
                    extractFromPdfUri(context, uri).getOrThrow()
                } else {
                    val bitmap = decodeBitmapFromUri(context, uri)
                        ?: throw IllegalArgumentException("Unable to decode image from URI.")
                    try {
                        extractErpFromBitmap(bitmap).getOrThrow()
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
        }

    fun extractErpFromBitmap(bitmap: Bitmap): Result<String> = runCatching {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val visionText = Tasks.await(
                recognizer.process(image),
                OCR_TIMEOUT_SECONDS,
                TimeUnit.SECONDS
            )
            val rawText = visionText.text
            val match = ERP_REGEX.find(rawText)?.value
                ?: ERP_REGEX.find(rawText.uppercase())?.value
            match ?: throw NoSuchElementException(
                "No valid ERP ID (e.g. 0261ITExxx) found in the provided document."
            )
        } finally {
            recognizer.close()
        }
    }

    private fun extractFromPdfUri(context: Context, uri: Uri): Result<String> = runCatching {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalArgumentException("Unable to open PDF file descriptor.")
        pfd.use { descriptor ->
            PdfRenderer(descriptor).use { renderer ->
                val pageCount = minOf(renderer.pageCount, MAX_PDF_PAGES)
                for (pageIndex in 0 until pageCount) {
                    renderer.openPage(pageIndex).use { page ->
                        val scale = 2
                        val width = (page.width * scale).coerceIn(1, MAX_IMAGE_DIM)
                        val height = (page.height * scale).coerceIn(1, MAX_IMAGE_DIM)
                        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        try {
                            bitmap.eraseColor(Color.WHITE)
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val result = extractErpFromBitmap(bitmap)
                            if (result.isSuccess) {
                                return@runCatching result.getOrThrow()
                            }
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }
                throw NoSuchElementException(
                    "No valid ERP ID (e.g. 0261ITExxx) found in the PDF."
                )
            }
        }
    }

    private fun decodeBitmapFromUri(context: Context, uri: Uri): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val maxSide = maxOf(info.size.width, info.size.height)
                if (maxSide > MAX_IMAGE_DIM) {
                    val ratio = MAX_IMAGE_DIM.toFloat() / maxSide.toFloat()
                    decoder.setTargetSize(
                        (info.size.width * ratio).toInt().coerceAtLeast(1),
                        (info.size.height * ratio).toInt().coerceAtLeast(1)
                    )
                }
            }
        }

        val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOptions)
        }
        var sampleSize = 1
        while (
            boundsOptions.outWidth / sampleSize > MAX_IMAGE_DIM ||
            boundsOptions.outHeight / sampleSize > MAX_IMAGE_DIM
        ) {
            sampleSize *= 2
        }
        val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOptions)
        }
    }
}
