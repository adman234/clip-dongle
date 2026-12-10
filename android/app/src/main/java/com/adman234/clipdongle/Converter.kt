package com.adman234.clipdongle

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.ext.SdkExtensions
import android.text.Html
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

/** File bytes to text: documents, PDFs (text layer, else OCR) and pictures (OCR). */
object Converter {
    private val IMAGE_EXT = setOf("png", "jpg", "jpeg", "webp", "bmp", "gif", "heic", "heif")
    private const val OCR_PAGES = 5

    fun isImage(name: String) = TextExtract.extension(name) in IMAGE_EXT

    /** Formats Claude can read itself: better shared as the file than as extracted text. */
    fun claudeReadsFile(name: String) = TextExtract.extension(name).let {
        it in IMAGE_EXT || it == "pdf" || it == "docx"
    }

    suspend fun toText(ctx: Context, name: String, bytes: ByteArray): String? =
        withContext(Dispatchers.Default) {
            runCatching {
                when (TextExtract.extension(name)) {
                    "html", "htm", "xhtml" ->
                        Html.fromHtml(TextExtract.decode(bytes), Html.FROM_HTML_MODE_COMPACT)
                            .toString().trim() + "\n"
                    "pdf" -> pdf(ctx, bytes)
                    in IMAGE_EXT -> BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { ocr(it) }
                    else -> TextExtract.extract(name, bytes)
                }
            }.getOrNull()?.takeIf { it.isNotBlank() }
        }

    suspend fun ocr(bitmap: Bitmap, rotation: Int = 0): String? =
        suspendCancellableCoroutine { cont ->
            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            recognizer.process(InputImage.fromBitmap(bitmap, rotation))
                .addOnSuccessListener { cont.resume(it.text) }
                .addOnFailureListener { cont.resume(null) }
                .addOnCompleteListener { recognizer.close() }
        }

    private fun hasPdfText() = Build.VERSION.SDK_INT >= 35 &&
        SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 13

    private suspend fun pdf(ctx: Context, bytes: ByteArray): String? {
        val tmp = File.createTempFile("in", ".pdf", ctx.cacheDir)
        try {
            tmp.writeBytes(bytes)
            ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                PdfRenderer(fd).use { r ->
                    if (hasPdfText()) {
                        val text = buildString {
                            for (i in 0 until r.pageCount) {
                                r.openPage(i).use { page ->
                                    page.textContents.forEach { append(it.text).append('\n') }
                                }
                                if (i + 1 < r.pageCount) append('\n')
                            }
                        }
                        if (text.isNotBlank()) return text
                    }
                    // Scanned PDF (or older Android): read the first pages with OCR.
                    return buildString {
                        for (i in 0 until minOf(r.pageCount, OCR_PAGES)) {
                            r.openPage(i).use { page ->
                                val scale = 2
                                val bmp = Bitmap.createBitmap(page.width * scale, page.height * scale, Bitmap.Config.ARGB_8888)
                                bmp.eraseColor(Color.WHITE)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                ocr(bmp)?.let { append(it).append("\n\n") }
                                bmp.recycle()
                            }
                        }
                    }
                }
            }
        } finally {
            tmp.delete()
        }
    }
}
