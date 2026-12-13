package com.adman234.clipdongle

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

object Notify {
    const val ID_CONNECTION = 1
    private const val ID_RECEIVED = 2
    private const val ID_PROBLEM = 3

    private const val CH_CONNECTION = "connection"
    private const val CH_RECEIVED = "received"
    private const val CH_PROBLEM = "problem"

    fun createChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannels(
            listOf(
                NotificationChannel(CH_CONNECTION, "Dongle connection", NotificationManager.IMPORTANCE_MIN),
                NotificationChannel(CH_RECEIVED, "Text from the PC", NotificationManager.IMPORTANCE_HIGH),
                NotificationChannel(CH_PROBLEM, "Problems", NotificationManager.IMPORTANCE_DEFAULT),
            ),
        )
    }

    private fun openApp(ctx: Context) = PendingIntent.getActivity(
        ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    fun connection(ctx: Context, text: String): Notification =
        Notification.Builder(ctx, CH_CONNECTION)
            .setSmallIcon(R.drawable.ic_stat_dongle)
            .setContentTitle("Clip Dongle")
            .setContentText(text)
            .setContentIntent(openApp(ctx))
            .setOngoing(true)
            .build()

    fun updateConnection(ctx: Context, text: String) {
        ctx.getSystemService(NotificationManager::class.java).notify(ID_CONNECTION, connection(ctx, text))
    }

    fun received(ctx: Context, r: Deliver.Received) {
        val prefs = Prefs(ctx)
        // Text is already on the clipboard; only files (which aren't) always notify.
        if (r.text != null && !prefs.notifyCopied) return
        val title = when {
            r.text != null -> "Copied from PC: ${r.name}"
            else -> "Got ${r.name} from the PC"
        }
        val body = when {
            r.text == null -> "Couldn't read it as text. Share it to open or save it."
            r.sensitive -> "On your clipboard (hidden: may be a password)"
            else -> r.text.take(200)
        }
        val share = PendingIntent.getActivity(
            ctx, 2, Share.chooser(ctx, r), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = Notification.Builder(ctx, CH_RECEIVED)
            .setSmallIcon(R.drawable.ic_stat_dongle)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true)
            .setVisibility(if (r.sensitive) Notification.VISIBILITY_PRIVATE else Notification.VISIBILITY_PUBLIC)
        if (prefs.showClaude) {
            val claude = PendingIntent.getActivity(
                ctx, 1, Share.toClaude(ctx, r), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            b.addAction(Notification.Action.Builder(null, "Send to Claude", claude).build())
        }
        b.addAction(Notification.Action.Builder(null, "Share", share).build())
        ctx.getSystemService(NotificationManager::class.java).notify(ID_RECEIVED, b.build())
    }

    fun problem(ctx: Context, title: String, text: String) {
        val n = Notification.Builder(ctx, CH_PROBLEM)
            .setSmallIcon(R.drawable.ic_stat_dongle)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(ID_PROBLEM, n)
    }
}
