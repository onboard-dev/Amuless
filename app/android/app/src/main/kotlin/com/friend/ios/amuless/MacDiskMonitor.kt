package com.friend.ios.amuless

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Warns when the Mac running the Whisper server is nearly out of disk space. A full disk made
 * every upload fail overnight once. The server reports its free space on `GET /amuless`;
 * the always-on service calls [check] every 30 minutes (network, so off the main thread).
 */
object MacDiskMonitor {
    private const val PREFS = "amuless_macdisk"
    private const val CHANNEL = "amuless_alerts_disk"
    private const val NOTIFICATION_ID = 4102
    const val LOW_MB = 5_000L
    private const val RENOTIFY_MS = 12 * 3600_000L

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Last known free space (MB) and when it was read, or null if never read. */
    fun last(c: Context): Pair<Long, Long>? {
        val p = prefs(c)
        return if (p.contains("free_mb")) p.getLong("free_mb", 0L) to p.getLong("at", 0L) else null
    }

    fun check(c: Context) {
        val settings = AmulessSettings.whisperModel(c)
        var free: Long? = null
        for (url in AmulessSettings.whisperUrls(c)) {
            free = WhisperClient(url, settings).freeDiskMb()
            if (free != null) break
        }
        if (free == null) return // unreachable or a plain Whisper server: nothing to say
        val now = System.currentTimeMillis()
        val p = prefs(c)
        p.edit().putLong("free_mb", free).putLong("at", now).apply()
        if (free >= LOW_MB) {
            if (p.getLong("notified_at", 0L) != 0L) {
                manager(c).cancel(NOTIFICATION_ID)
                p.edit().putLong("notified_at", 0L).apply()
                EventLog.add(c, "Mac のディスクの空きが回復: ${free}MB")
            }
            return
        }
        if (now - p.getLong("notified_at", 0L) < RENOTIFY_MS) return
        p.edit().putLong("notified_at", now).apply()
        EventLog.add(c, "Mac のディスクの空きが少なくなっています: ${free}MB")
        notifyLow(c, free)
    }

    private fun manager(c: Context) = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun notifyLow(c: Context, freeMb: Long) {
        try {
            val nm = manager(c)
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Mac のディスク容量", NotificationManager.IMPORTANCE_HIGH))
            }
            val open = c.packageManager.getLaunchIntentForPackage(c.packageName)
            val pi = PendingIntent.getActivity(c, 0, open ?: Intent(), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val n = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(c, CHANNEL) else Notification.Builder(c))
                .setSmallIcon(c.applicationInfo.icon)
                .setContentTitle("Mac のディスクの空きが少なくなっています")
                .setContentText("残り約${freeMb / 1000}GB です。0 になると文字起こしが止まります。空きを作ってください。")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIFICATION_ID, n)
        } catch (_: Exception) {
        }
    }
}
