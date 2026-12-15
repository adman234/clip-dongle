package com.adman234.clipdongle

import android.content.Context
import android.util.Base64
import java.security.SecureRandom

/** App settings and the dongle's details. */
class Prefs(ctx: Context) {
    private val p = ctx.applicationContext.getSharedPreferences("clipdongle", Context.MODE_PRIVATE)

    /** Bluetooth address of the paired dongle. */
    var address: String?
        get() = p.getString("address", null)
        set(v) = p.edit().putString("address", v).remove("key_sent_to").apply()

    /** AES key shared with the dongle for NFC (made once, sent over Bluetooth). */
    val nfcKey: ByteArray
        get() {
            p.getString("nfc_key", null)?.let { return Base64.decode(it, Base64.NO_WRAP) }
            val k = ByteArray(32).also { SecureRandom().nextBytes(it) }
            p.edit().putString("nfc_key", Base64.encodeToString(k, Base64.NO_WRAP)).apply()
            return k
        }

    val hasNfcKey get() = p.contains("nfc_key")

    var keySentTo: String?
        get() = p.getString("key_sent_to", null)
        set(v) = p.edit().putString("key_sent_to", v).apply()

    /** Milliseconds after each key press and release (1-50). */
    var typingDelay: Int
        get() = p.getInt("typing_delay", 8)
        set(v) = p.edit().putInt("typing_delay", v.coerceIn(1, 50)).apply()

    /** "Get PC clipboard" presses Ctrl+C first, so selected text is copied. */
    var grabCopyFirst: Boolean
        get() = p.getBoolean("grab_copy_first", true)
        set(v) = p.edit().putBoolean("grab_copy_first", v).apply()

    /** "Get PC clipboard" replaces the PC's clipboard afterwards. */
    var grabClearPc: Boolean
        get() = p.getBoolean("grab_clear_pc", true)
        set(v) = p.edit().putBoolean("grab_clear_pc", v).apply()

    /** Mark text from the PC as sensitive (hidden in previews). */
    var receivedSensitive: Boolean
        get() = p.getBoolean("received_sensitive", true)
        set(v) = p.edit().putBoolean("received_sensitive", v).apply()

    /** Clear the phone's clipboard this long after copying sensitive text (0 = never). */
    var clearClipSeconds: Int
        get() = p.getInt("clear_clip_seconds", 60)
        set(v) = p.edit().putInt("clear_clip_seconds", v).apply()

    /** After typing a clip marked sensitive (passwords), clear the phone's clipboard. */
    var clearAfterTyping: Boolean
        get() = p.getBoolean("clear_after_typing", true)
        set(v) = p.edit().putBoolean("clear_after_typing", v).apply()

    /** Show a notification when text from the PC lands on the clipboard. Files always notify. */
    var notifyCopied: Boolean
        get() = p.getBoolean("notify_copied", false)
        set(v) = p.edit().putBoolean("notify_copied", v).apply()

    /** Show "Send to Claude" buttons in the app and on notifications. */
    var showClaude: Boolean
        get() = p.getBoolean("show_claude", false)
        set(v) = p.edit().putBoolean("show_claude", v).apply()

    /** Stay connected while the app is closed (needs a notification). Off: only while the app or a tile is in use. */
    var background: Boolean
        get() = p.getBoolean("background", false)
        set(v) = p.edit().putBoolean("background", v).apply()

    /** Use NFC only: no Bluetooth once the dongle has the NFC key. */
    var nfcOnly: Boolean
        get() = p.getBoolean("nfc_only", false)
        set(v) = p.edit().putBoolean("nfc_only", v).apply()

    /** The dongle has this phone's NFC key, so NFC works without Bluetooth. */
    val nfcReady get() = address != null && keySentTo == address

    /** NFC only is on and possible: don't connect over Bluetooth. */
    val bluetoothOff get() = nfcOnly && nfcReady
}
