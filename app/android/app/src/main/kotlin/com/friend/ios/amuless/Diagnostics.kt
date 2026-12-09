package com.friend.ios.amuless

import android.app.ActivityManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Evidence for "why was the always-on service killed?". Three pieces:
 *
 *  - [snapshot]: a one-line picture of the phone (battery, charging, battery saver, Doze, free memory,
 *    app standby bucket, battery-optimisation exemption).
 *  - [heartbeat]: the service saves a snapshot every minute, so after a kill we know the last moment the
 *    process was alive and what the phone looked like then.
 *  - [onProcessStart]: on every new process (service, screen, alarm, companion callback) logs who started it
 *    and, once, why earlier processes ended (Android's exit history) next to that last heartbeat.
 */
object Diagnostics {
    private const val PREFS = "amuless_diag"
    private const val HEARTBEAT_EVERY_MS = 60_000L
    private val hms get() = SimpleDateFormat("HH:mm:ss", Locale.US)
    @Volatile private var processLogged = false

    fun snapshot(c: Context): String = try {
        val bm = c.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val pm = c.getSystemService(Context.POWER_SERVICE) as PowerManager
        val am = c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val sticky = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = (sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val bucket = try {
            val b = (c.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager).appStandbyBucket
            when (b) { 10 -> "アクティブ"; 20 -> "よく使う"; 30 -> "普通"; 40 -> "まれ"; 45 -> "制限"; 5 -> "除外"; else -> "$b" }
        } catch (_: Exception) { "?" }
        listOf(
            "電池 ${bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)}%${if (plugged) " 充電中" else " 放電中"}",
            "省電力${if (pm.isPowerSaveMode) "オン" else "オフ"}",
            "Doze${if (pm.isDeviceIdleMode) "中" else "なし"}",
            "空きメモリ ${mem.availMem / 1_048_576}MB${if (mem.lowMemory) "(逼迫)" else ""}",
            "待機区分 $bucket",
            "電池最適化の除外${if (pm.isIgnoringBatteryOptimizations(c.packageName)) "あり" else "なし"}",
        ).joinToString(" / ")
    } catch (e: Exception) {
        "状態を取得できません(${e.javaClass.simpleName})"
    }

    /** Called every minute while the service lives. Cheap: one small preferences write. */
    fun heartbeat(c: Context, source: String) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("hb_at", System.currentTimeMillis()).putString("hb_snap", snapshot(c)).putString("hb_src", source).apply()
    }

    fun heartbeatInterval() = HEARTBEAT_EVERY_MS

    /** Logs the start of this process (once per process) and, once each, the endings of earlier ones. */
    fun onProcessStart(c: Context, source: String) {
        if (processLogged) return
        processLogged = true
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val hb = p.getLong("hb_at", 0L)
        EventLog.add(c, "プロセス開始(起動元: $source)/ ${snapshot(c)}")
        recordPastExits(c, hb, p.getString("hb_snap", "").orEmpty(), p.getString("hb_src", "").orEmpty())
        // A fresh process starts a new heartbeat series.
        p.edit().putLong("hb_at", 0L).apply()
    }

    private val REASONS = mapOf(
        1 to "自分で終了", 2 to "シグナルで強制終了(SIGKILL など)", 3 to "メモリ不足", 4 to "クラッシュ", 5 to "ネイティブのクラッシュ",
        6 to "応答なし(ANR)", 7 to "初期化の失敗", 8 to "権限の変更", 9 to "リソースの使いすぎ", 10 to "ユーザーが終了",
        11 to "ユーザーが停止", 12 to "依存先の終了", 13 to "その他", 14 to "フリーザー(凍結)", 15 to "パッケージの状態変更", 16 to "アプリの更新",
    )

    private fun importanceName(i: Int) = when {
        i <= 100 -> "前面"
        i <= 125 -> "前面サービス"
        i <= 230 -> "目に見える/知覚できる"
        i <= 300 -> "サービス"
        else -> "キャッシュ"
    } + "($i)"

    /** Android 11+: why earlier processes ended, newer than the last one already logged. */
    private fun recordPastExits(c: Context, lastHeartbeat: Long, hbSnap: String, hbSrc: String) {
        if (Build.VERSION.SDK_INT < 30) return
        try {
            val am = c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val prefs = c.getSharedPreferences("amuless_events", Context.MODE_PRIVATE)
            val seen = prefs.getLong("last_exit_ts", 0L)
            val exits = am.getHistoricalProcessExitReasons(c.packageName, 0, 10).filter { it.timestamp > seen }.sortedBy { it.timestamp }
            for ((i, e) in exits.withIndex()) {
                val reason = REASONS[e.reason] ?: "理由 ${e.reason}"
                val desc = e.description?.takeIf { it.isNotBlank() }?.let { " / 説明「$it」" }.orEmpty()
                val alive = if (i == exits.lastIndex && lastHeartbeat > 0) {
                    val gapMin = ((e.timestamp - lastHeartbeat) / 60_000).coerceAtLeast(0)
                    " / 最後の生存確認 ${hms.format(Date(lastHeartbeat))}(終了の ${gapMin} 分前、起動元 $hbSrc)直前の状態: $hbSnap"
                } else ""
                EventLog.add(
                    c,
                    "前回のプロセスが終了: $reason / 終了時の重要度 ${importanceName(e.importance)} / 状態コード ${e.status}$desc$alive",
                    e.timestamp,
                )
            }
            if (exits.isNotEmpty()) prefs.edit().putLong("last_exit_ts", exits.last().timestamp).apply()
        } catch (_: Exception) {
        }
    }
}
