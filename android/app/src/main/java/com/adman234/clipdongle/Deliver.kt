package com.adman234.clipdongle

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** What happens to a file from the PC: text on the clipboard, a notification, the file kept for sharing. */
object Deliver {
    data class Received(
        val name: String,
        val text: String?,
        val file: File,
        val sensitive: Boolean,
        val via: String,
        val at: Long = System.currentTimeMillis(),
    )

    private val _last = MutableStateFlow<Received?>(null)
    val last: StateFlow<Received?> = _last

    private const val KEEP_MS = 60 * 60 * 1000L

    fun receivedDir(ctx: Context) = File(ctx.cacheDir, "received").apply { mkdirs() }

    suspend fun handle(ctx: Context, name: String, bytes: ByteArray, via: String): Received {
        val dir = receivedDir(ctx)
        // Files from the PC are kept for an hour, for sharing.
        dir.listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > KEEP_MS) it.delete() }
        val safe = name.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").ifBlank { "file" }
        val file = File(dir, safe).apply { writeBytes(bytes) }

        val prefs = Prefs(ctx)
        val text = Converter.toText(ctx, name, bytes)
        if (text != null) {
            Clip.copy(ctx, "From PC", text, prefs.receivedSensitive, prefs.clearClipSeconds)
        }
        val r = Received(name, text, file, prefs.receivedSensitive, via)
        _last.value = r
        Notify.received(ctx, r)
        return r
    }
}

/** Sharing things to Claude or anywhere else. */
object Share {
    const val CLAUDE_PACKAGE = "com.anthropic.claude"

    private fun uri(ctx: Context, f: File) =
        FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)

    private fun mime(name: String) =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(TextExtract.extension(name)) ?: "application/octet-stream"

    /** Send intent for a received item: the file for formats Claude reads itself, else the text. */
    fun sendIntent(ctx: Context, r: Deliver.Received): Intent {
        val asFile = r.text == null || Converter.claudeReadsFile(r.name)
        return if (asFile) {
            val u = uri(ctx, r.file)
            Intent(Intent.ACTION_SEND).setType(mime(r.name))
                .putExtra(Intent.EXTRA_STREAM, u)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .also { it.clipData = ClipData.newRawUri(r.name, u) }
        } else {
            text(r.text!!)
        }
    }

    fun text(text: String): Intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)

    fun claudeInstalled(ctx: Context) =
        runCatching { ctx.packageManager.getPackageInfo(CLAUDE_PACKAGE, 0) }.isSuccess

    /** Straight into the Claude app if it's installed, otherwise the share sheet. */
    fun toClaude(ctx: Context, r: Deliver.Received): Intent = toClaude(ctx, sendIntent(ctx, r))

    fun toClaude(ctx: Context, send: Intent): Intent =
        if (claudeInstalled(ctx)) {
            Intent(send).setPackage(CLAUDE_PACKAGE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent.createChooser(send, "Send to").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun chooser(ctx: Context, r: Deliver.Received): Intent =
        Intent.createChooser(sendIntent(ctx, r), r.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun start(ctx: Context, intent: Intent) {
        try {
            ctx.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            ctx.startActivity(Intent.createChooser(intent, "Send to").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
