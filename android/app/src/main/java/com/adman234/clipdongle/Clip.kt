package com.adman234.clipdongle

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle

/** The phone's clipboard. */
object Clip {
    private val main = Handler(Looper.getMainLooper())
    private var lastSet = 0L

    private fun cm(ctx: Context) = ctx.getSystemService(ClipboardManager::class.java)

    /**
     * Copy [text]. Sensitive text is hidden in Android's clipboard preview and
     * keyboard suggestions, and cleared after [clearAfterSeconds] (0 = never).
     */
    fun copy(ctx: Context, label: String, text: String, sensitive: Boolean, clearAfterSeconds: Int) {
        val clip = ClipData.newPlainText(label, text)
        if (sensitive) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        val app = ctx.applicationContext
        cm(app).setPrimaryClip(clip)
        val stamp = System.nanoTime()
        lastSet = stamp
        if (sensitive && clearAfterSeconds > 0) {
            main.postDelayed({
                // Only if nothing newer was copied by this app since.
                if (lastSet == stamp) cm(app).clearPrimaryClip()
            }, clearAfterSeconds * 1000L)
        }
    }

    /** Clipboard text. Only works while an activity of this app has focus. */
    fun read(ctx: Context): Pair<String, Boolean>? {
        val clip = cm(ctx).primaryClip ?: return null
        if (clip.itemCount == 0) return null
        val text = clip.getItemAt(0).coerceToText(ctx)?.toString() ?: return null
        val sensitive = clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true
        return text to sensitive
    }

    fun clear(ctx: Context) = cm(ctx).clearPrimaryClip()
}
