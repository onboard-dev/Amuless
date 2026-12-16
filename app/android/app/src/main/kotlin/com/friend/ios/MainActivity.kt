package com.friend.ios

import android.content.Intent
import androidx.annotation.NonNull
import com.friend.ios.ble.BleHostApiImpl
import com.friend.ios.ble.OmiBleForegroundService
import com.friend.ios.ble.OmiBleManager
import android.os.Handler
import android.os.Looper
import com.friend.ios.amuless.AmulessSettings
import com.friend.ios.amuless.MemoriaClient
import com.friend.ios.amuless.Transcriber
import com.friend.ios.amuless.WhisperClient
import com.friend.ios.limitless.DrainSchedule
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

/** Amuless host activity: only the native BLE bridge (Pigeon) is wired up. */
class MainActivity : FlutterActivity() {
    private var bleHostApiImpl: BleHostApiImpl? = null

    /** The window is transparent: Flutter draws only a bottom sheet over whatever is behind. */
    override fun getBackgroundMode() = io.flutter.embedding.android.FlutterActivityLaunchConfigs.BackgroundMode.transparent

    override fun configureFlutterEngine(@NonNull flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        OmiBleManager.initialize(application)
        com.friend.ios.amuless.Diagnostics.onProcessStart(applicationContext, "アプリ画面")
        com.friend.ios.amuless.EventLog.add(applicationContext, "アプリ画面を開いた")
        getSharedPreferences("FlutterSharedPreferences", MODE_PRIVATE)
            .edit()
            .putBoolean("flutter.nativeBleForegroundReady", false)
            .apply()
        OmiBleManager.isFlutterAlive = true
        OmiBleManager.instance.flutterApi = BleFlutterApi(flutterEngine.dartExecutor.binaryMessenger)
        val hostApi = BleHostApiImpl { this }
        hostApi.initCompanionManager(this)
        bleHostApiImpl = hostApi
        BleHostApi.setUp(flutterEngine.dartExecutor.binaryMessenger, hostApi)

        // Amuless: drain schedule (daily time, drain now, status)
        DrainSchedule.arm(applicationContext)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "com.amuless/drain").setMethodCallHandler { call, result ->
            when (call.method) {
                "setTime" -> {
                    val h = call.argument<Int>("hour")
                    val m = call.argument<Int>("minute")
                    if (h == null || m == null) {
                        result.error("bad_args", "hour and minute are required", null)
                    } else {
                        DrainSchedule.setTime(applicationContext, h, m)
                        result.success(null)
                    }
                }
                "drainNow" -> {
                    DrainSchedule.requestNow(applicationContext)
                    OmiBleForegroundService.instance?.drainTick()
                    result.success(OmiBleForegroundService.instance != null)
                }
                "getSettings" -> {
                    val ctx = applicationContext
                    result.success(
                        mapOf(
                            "whisperUrl" to AmulessSettings.whisperUrl(ctx),
                            "whisperModel" to AmulessSettings.whisperModel(ctx),
                            "whisperFallbackUrl" to AmulessSettings.whisperFallbackUrl(ctx),
                            "memoriaUrl" to AmulessSettings.memoriaUrl(ctx),
                            "hasToken" to AmulessSettings.hasToken(ctx),
                            "notebookId" to AmulessSettings.notebookId(ctx),
                            "notebookTitle" to AmulessSettings.notebookTitle(ctx),
                        ),
                    )
                }
                "saveSettings" -> {
                    AmulessSettings.save(
                        applicationContext,
                        call.argument<String>("whisperUrl"),
                        call.argument<String>("whisperModel"),
                        call.argument<String>("memoriaUrl"),
                        call.argument<String>("token"),
                        call.argument<String>("notebookId"),
                        call.argument<String>("notebookTitle"),
                        call.argument<String>("whisperFallbackUrl"),
                    )
                    result.success(null)
                }
                "testConnections" -> {
                    val ctx = applicationContext
                    val main = Handler(Looper.getMainLooper())
                    Thread {
                        val msgs = ArrayList<String>()
                        val wUrls = AmulessSettings.whisperUrls(ctx)
                        if (wUrls.isEmpty()) msgs.add("Whisper: URL が未入力です")
                        for ((i, wUrl) in wUrls.withIndex()) {
                            msgs.add("Whisper(${if (i == 0) "メイン" else "予備"}): " + (WhisperClient(wUrl, AmulessSettings.whisperModel(ctx)).ping() ?: "OK"))
                        }
                        val mUrl = AmulessSettings.memoriaUrl(ctx)
                        val token = AmulessSettings.token(ctx)
                        msgs.add(
                            if (mUrl.isEmpty()) "memoria: URL が未入力です"
                            else if (token == null) "memoria: トークンが未入力です"
                            else "memoria: " + (MemoriaClient(mUrl, token, AmulessSettings.notebookId(ctx)).check() ?: "OK(ノートブック「${AmulessSettings.notebookTitle(ctx)}」とセクションを確認)"),
                        )
                        main.post { result.success(msgs) }
                    }.start()
                }
                "listNotebooks" -> {
                    val ctx = applicationContext
                    val main = Handler(Looper.getMainLooper())
                    Thread {
                        val url = AmulessSettings.memoriaUrl(ctx)
                        val token = AmulessSettings.token(ctx)
                        val reply: Map<String, Any?> = if (url.isEmpty() || token == null) {
                            mapOf("error" to "先に memoria の URL とトークンを入力して保存してください")
                        } else try {
                            mapOf("notebooks" to MemoriaClient(url, token).notebooks().map { mapOf("id" to it.first, "title" to it.second) })
                        } catch (e: com.friend.ios.amuless.MemoriaException) {
                            mapOf("error" to e.message)
                        }
                        main.post { result.success(reply) }
                    }.start()
                }
                "listNotes", "readNote" -> {
                    val ctx = applicationContext
                    val main = Handler(Looper.getMainLooper())
                    val noteId = call.argument<String>("id")
                    val isList = call.method == "listNotes"
                    Thread {
                        val url = AmulessSettings.memoriaUrl(ctx)
                        val token = AmulessSettings.token(ctx)
                        val reply: Map<String, Any?> = if (url.isEmpty() || token == null) {
                            mapOf("error" to "memoria の URL とトークンを設定してください")
                        } else try {
                            val client = MemoriaClient(url, token, AmulessSettings.notebookId(ctx))
                            if (isList) mapOf("notes" to client.recentNotes().map { mapOf("id" to it.id, "title" to it.title, "createdAt" to it.createdAt) })
                            else mapOf("html" to client.noteHtml(noteId.orEmpty()))
                        } catch (e: com.friend.ios.amuless.MemoriaException) {
                            mapOf("error" to e.message)
                        }
                        main.post { result.success(reply) }
                    }.start()
                }
                "probe" -> {
                    val ctx = applicationContext
                    when (call.argument<String>("op")) {
                        "on" -> com.friend.ios.amuless.ButtonProbe.setEnabled(ctx, true)
                        "off" -> com.friend.ios.amuless.ButtonProbe.setEnabled(ctx, false)
                        "clear" -> com.friend.ios.amuless.ButtonProbe.clear(ctx)
                    }
                    result.success(mapOf("enabled" to com.friend.ios.amuless.ButtonProbe.enabled(ctx), "lines" to com.friend.ios.amuless.ButtonProbe.lines(ctx)))
                }
                "setPauseReminder" -> {
                    com.friend.ios.amuless.RecordingMonitor.setReminderMinutes(applicationContext, call.argument<Int>("minutes") ?: 60)
                    result.success(null)
                }
                "events" -> {
                    val ctx = applicationContext
                    if (call.argument<String>("op") == "clear") com.friend.ios.amuless.EventLog.clear(ctx)
                    result.success(com.friend.ios.amuless.EventLog.lines(ctx))
                }
                "doneFiles" -> {
                    val dir = Transcriber.audioDir(applicationContext)
                    result.success(
                        if (dir == null) emptyList<Map<String, Any?>>()
                        else com.friend.ios.amuless.RecordingFiles.done(dir).map {
                            mapOf("name" to it.name, "startSec" to com.friend.ios.amuless.RecordingFiles.doneStartSec(it), "size" to it.length())
                        },
                    )
                }
                "exportWav" -> {
                    val ctx = applicationContext
                    val dir = Transcriber.audioDir(ctx)
                    val names = call.argument<List<String>>("names").orEmpty()
                    val main = Handler(Looper.getMainLooper())
                    Thread {
                        val paths = if (dir == null) emptyList() else com.friend.ios.amuless.RecordingFiles.exportWav(ctx, dir, names)
                        main.post { result.success(paths) }
                    }.start()
                }
                "cancelPending" -> result.success(Transcriber.cancelPending(applicationContext))
                "requeueDone" -> {
                    val dir = Transcriber.audioDir(applicationContext)
                    val names = call.argument<List<String>>("names").orEmpty()
                    // A run in progress (or files already waiting) would pick up the replace flag meant for this batch.
                    val busy = Transcriber.state(applicationContext).let { it.running || it.pending > 0 }
                    val n = if (dir == null) 0 else if (busy) -1 else com.friend.ios.amuless.RecordingFiles.requeue(dir, names)
                    if (n > 0) {
                        applicationContext.getSharedPreferences("amuless_transcribe", MODE_PRIVATE).edit()
                            .putBoolean(Transcriber.REPLACE_NEXT, call.argument<Boolean>("replace") == true).apply()
                        Transcriber.kick(applicationContext, manual = true)
                    }
                    result.success(n)
                }
                "processNow" -> {
                    // Same pipeline as the nightly run: drain the pendant (starting the service if it is gone),
                    // then transcribe whatever is waiting. Progress shows in the existing cards.
                    val ctx = applicationContext
                    DrainSchedule.requestNow(ctx)
                    val svc = OmiBleForegroundService.instance
                    val how = if (svc != null) { svc.drainTick(); "service" }
                        else if (OmiBleForegroundService.startSavedDevice(ctx, "HomeCard")) "restarted" else "no_device"
                    com.friend.ios.amuless.EventLog.add(ctx, "ホーム画面の「今すぐ処理する」を押した(常駐サービス: $how)")
                    Transcriber.kick(ctx, manual = true)
                    result.success(how)
                }
                "reconnect" -> {
                    val ok = OmiBleForegroundService.startSavedDevice(applicationContext, "HomeCard")
                    com.friend.ios.amuless.EventLog.add(applicationContext, "ホーム画面の「再接続」を押した(${if (ok) "要求を送信" else "保存された機器なし"})")
                    result.success(ok)
                }
                "transcribeNow" -> {
                    Transcriber.kick(applicationContext, manual = true)
                    result.success(null)
                }
                "status" -> {
                    val ctx = applicationContext
                    val tr = Transcriber.state(ctx)
                    val flutterPrefs = ctx.getSharedPreferences("FlutterSharedPreferences", MODE_PRIVATE)
                    result.success(
                        mapOf(
                            "hour" to DrainSchedule.hour(ctx),
                            "minute" to DrainSchedule.minute(ctx),
                            "lastDoneAt" to DrainSchedule.lastDoneAt(ctx),
                            "lastResult" to DrainSchedule.lastResult(ctx),
                            "due" to DrainSchedule.isDue(ctx),
                            "draining" to flutterPrefs.getBoolean("flutter.pendantDraining", false),
                            "progressDone" to DrainSchedule.progress(ctx).first,
                            "progressTotal" to DrainSchedule.progress(ctx).second,
                            "tailscaleUp" to com.friend.ios.amuless.TailscaleState.isUp(ctx),
                            "signalAt" to com.friend.ios.amuless.RecordingMonitor.signalAt(ctx),
                            "pauseReminderMin" to com.friend.ios.amuless.RecordingMonitor.reminderMinutes(ctx),
                            "battery" to DrainSchedule.battery(ctx).first,
                            "batteryAt" to DrainSchedule.battery(ctx).second,
                            "pagesStored" to (flutterPrefs.all["flutter.pendantPagesStored"] as? Number)?.toLong(),
                            "totalPages" to (flutterPrefs.all["flutter.pendantTotalPages"] as? Number)?.toLong(),
                            "freePages" to (flutterPrefs.all["flutter.pendantFreePages"] as? Number)?.toLong(),
                            "serviceRunning" to (OmiBleForegroundService.instance != null),
                            "transcribing" to tr.running,
                            "transcribeResult" to tr.result,
                            "transcribeError" to tr.error,
                            "transcribeAt" to tr.at,
                            "pendingFiles" to tr.pending,
                            "backlogUnsent" to Transcriber.backlog(ctx).unsent,
                            "backlogUnposted" to Transcriber.backlog(ctx).unposted,
                            "overdue" to DrainSchedule.overdue(ctx),
                            "canReconnect" to OmiBleForegroundService.hasSavedDevice(ctx),
                        ),
                    )
                }
                else -> result.notImplemented()
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        // CompanionDeviceManager chooser result
        val address = bleHostApiImpl?.onActivityResult(requestCode, resultCode, data)
        if (address != null) {
            OmiBleForegroundService.startService(this, address, caller = "MainActivity.onActivityResult")
        }
    }

    override fun onResume() {
        super.onResume()
        OmiBleManager.isAppForeground = true
        OmiBleForegroundService.instance?.recordPermissionStates()
    }

    override fun onPause() {
        OmiBleManager.isAppForeground = false
        super.onPause()
    }

    // A hidden screen still holds the Flutter engine and its GPU buffers (~90 MB). The foreground service
    // shares this process, and under memory pressure the system kills the biggest one: so close the
    // screen a little after it goes out of sight. The service keeps running; the task stays in recents.
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var closedByIdle = false
    private val closeWhenHidden = Runnable {
        closedByIdle = true
        com.friend.ios.amuless.EventLog.add(applicationContext, "画面が見えなくなって${HIDDEN_CLOSE_MS / 1000}秒たったので、画面のメモリを解放(サービスは動作を継続)")
        finish()
    }

    override fun onStart() {
        super.onStart()
        uiHandler.removeCallbacks(closeWhenHidden)
    }

    override fun onStop() {
        super.onStop()
        uiHandler.removeCallbacks(closeWhenHidden)
        uiHandler.postDelayed(closeWhenHidden, HIDDEN_CLOSE_MS)
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(closeWhenHidden)
        OmiBleManager.isFlutterAlive = false
        getSharedPreferences("FlutterSharedPreferences", MODE_PRIVATE)
            .edit()
            .putBoolean("flutter.nativeBleForegroundReady", false)
            .apply()
        if (isFinishing && !closedByIdle && !OmiBleForegroundService.isPersistentModeEnabled(this)) {
            OmiBleForegroundService.stopService(this)
        }
        super.onDestroy()
    }

    companion object {
        private const val HIDDEN_CLOSE_MS = 30_000L
    }
}
