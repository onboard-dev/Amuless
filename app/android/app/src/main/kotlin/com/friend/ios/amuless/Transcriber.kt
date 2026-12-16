package com.friend.ios.amuless

import android.content.Context
import android.os.PowerManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Naming of drained recordings: `audio_<marker>_opus_fs320_16000_1_fs320_<startUnixSec>.bin`. */
object RecordingFiles {
    private val pattern = Regex("""^audio_(?:amulessbatchlimitless|omibatchlimitless)_opus_fs320_16000_1_fs320_(\d+)\.bin$""")
    const val DONE_SUFFIX = ".done"

    fun startSec(file: File): Long? = pattern.matchEntire(file.name)?.groupValues?.get(1)?.toLongOrNull()

    /** Finalized `.bin` files waiting to be transcribed, oldest first. */
    fun pending(dir: File): List<File> =
        (dir.listFiles() ?: emptyArray()).filter { startSec(it) != null && it.length() > 0 }.sortedBy { startSec(it) }

    fun transcriptCache(bin: File) = File(bin.parentFile, bin.name + ".json")

    /** Start time of a processed `<name>.bin.done` file, or null if [file] is not one. */
    fun doneStartSec(file: File): Long? =
        if (file.name.endsWith(DONE_SUFFIX)) pattern.matchEntire(file.name.removeSuffix(DONE_SUFFIX))?.groupValues?.get(1)?.toLongOrNull() else null

    /** Already-transcribed recordings still kept on the phone, newest first. */
    fun done(dir: File): List<File> =
        (dir.listFiles() ?: emptyArray()).filter { doneStartSec(it) != null }.sortedByDescending { doneStartSec(it) }

    /**
     * Decodes the named `.bin.done` files to 16 kHz mono WAVs in the app's external files folder
     * (`Android/data/<package>/files/wav`, readable with `adb pull`), for trying other Whisper setups on
     * the same audio. Returns the written file paths.
     */
    fun exportWav(context: Context, dir: File, names: List<String>): List<String> {
        val outDir = File(context.getExternalFilesDir(null) ?: return emptyList(), "wav").apply { mkdirs() }
        val fmt = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
        val out = ArrayList<String>()
        for (name in names) {
            val f = File(dir, name)
            if (f.parentFile != dir) continue
            val start = doneStartSec(f) ?: continue
            if (!f.exists()) continue
            val wav = File(outDir, "${fmt.format(java.util.Date(start * 1000))}.wav")
            try {
                OpusBinDecoder.decodeToWav(f, wav)
                out.add(wav.absolutePath)
            } catch (e: Exception) {
                android.util.Log.w("Amuless.Export", "export failed for $name: ${e.message}")
            }
        }
        return out
    }

    /** Turns the named `.bin.done` files back into `.bin` so the next run transcribes them again. Returns how many. */
    fun requeue(dir: File, names: List<String>): Int {
        var n = 0
        for (name in names) {
            val f = File(dir, name)
            // Only plain file names from the done list; anything else is ignored.
            if (f.parentFile != dir || doneStartSec(f) == null || !f.exists()) continue
            val bin = File(dir, name.removeSuffix(DONE_SUFFIX))
            transcriptCache(bin).delete() // never reuse an old (possibly poor) transcript
            if (!bin.exists() && f.renameTo(bin)) n++
        }
        return n
    }
}

/**
 * Turns drained recordings into one Memoria note per run:
 * decode (.bin -> WAV) -> Whisper -> merge -> Memoria. Each file's transcript is cached next to it so
 * a Memoria/network failure only repeats the failed step. Processed `.bin` files are renamed
 * `.bin.done` and deleted after [KEEP_DONE_DAYS] days.
 */
object Transcriber {
    private const val TAG = "Amuless.Transcribe"
    private const val PREFS = "amuless_transcribe"
    private const val RETRY_MS = 2 * 60_000L
    /** Set when the user re-queued recordings in "replace" mode; consumed by the next successful note write. */
    const val REPLACE_NEXT = "replace_next"
    /** A recording day runs from this hour to the same hour next day (04:00-04:00). */
    private const val NOTE_DAY_CUTOFF_HOUR = 4L
    private const val KEEP_DONE_DAYS = 7L
    private const val WAKELOCK_MS = 90 * 60_000L

    private val running = AtomicBoolean(false)
    @Volatile private var cancelRequested = false
    @Volatile private var activeWhisper: WhisperClient? = null
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "amuless-transcribe").apply { isDaemon = true } }

    data class State(val running: Boolean, val result: String, val error: String, val at: Long, val pending: Int)

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun audioDir(context: Context): File? =
        context.getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
            .getString("flutter.batchAudioDir", null)?.takeIf { it.isNotEmpty() }?.let(::File)

    fun state(context: Context): State {
        val p = prefs(context)
        val dir = audioDir(context)
        return State(
            running.get(), p.getString("result", "").orEmpty(), p.getString("error", "").orEmpty(),
            p.getLong("at", 0L), if (dir == null) 0 else RecordingFiles.pending(dir).size,
        )
    }

    /**
     * What is still waiting from yesterday or earlier (today's recordings belong to tonight's run and are not counted):
     * recordings not yet transcribed, and recordings transcribed (cached) but not yet written to Memoria. Only reads
     * file names and sizes.
     */
    data class Backlog(val unsent: Int, val unposted: Int)

    fun backlog(context: Context): Backlog {
        val dir = audioDir(context) ?: return Backlog(0, 0)
        val todayStart = java.time.LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
        val old = RecordingFiles.pending(dir).filter { (RecordingFiles.startSec(it) ?: Long.MAX_VALUE) < todayStart }
        val cached = old.count { RecordingFiles.transcriptCache(it).exists() }
        return Backlog(old.size - cached, cached)
    }

    /** The first configured Whisper URL that answers; the main one if none do (so the error names it). */
    private fun chooseWhisper(context: Context): WhisperClient {
        val model = AmulessSettings.whisperModel(context)
        val urls = AmulessSettings.whisperUrls(context)
        for ((i, url) in urls.withIndex()) {
            val client = WhisperClient(url, model)
            if (client.ping() == null) {
                // Retries run every few minutes: say it once an hour, not every time.
                if (i > 0 && System.currentTimeMillis() - prefs(context).getLong("fallback_logged_at", 0L) > 3600_000L) {
                    prefs(context).edit().putLong("fallback_logged_at", System.currentTimeMillis()).apply()
                    EventLog.add(context, "メインの Whisper につながらないため、予備の URL を使用")
                }
                return client
            }
        }
        return WhisperClient(urls.firstOrNull().orEmpty(), model)
    }

    /** Puts a failure in the event log when it is new, or at most every 30 minutes (retries come every 2). */
    private fun logFailure(context: Context, line: String) {
        val p = prefs(context)
        if (line != p.getString("fail_logged", "") || System.currentTimeMillis() - p.getLong("fail_logged_at", 0L) > 30 * 60_000L) {
            p.edit().putString("fail_logged", line).putLong("fail_logged_at", System.currentTimeMillis()).apply()
            EventLog.add(context, line)
        }
    }

    private fun record(context: Context, result: String, error: String = "", retryable: Boolean = false) {
        prefs(context).edit().putString("result", result).putString("error", error).putLong("at", System.currentTimeMillis())
            .putLong("next_attempt_at", if (retryable) System.currentTimeMillis() + RETRY_MS else 0L).apply()
    }

    /** True when there is work, nothing is running, and any back-off has passed. */
    fun shouldRetry(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (running.get() || !AmulessSettings.isConfigured(context)) return false
        val dir = audioDir(context) ?: return false
        if (RecordingFiles.pending(dir).isEmpty()) return false
        return nowMs >= prefs(context).getLong("next_attempt_at", 0L)
    }

    /**
     * Gives up on everything waiting to be transcribed: the `.bin` files go back to `.bin.done` (kept 7 days,
     * can be re-queued from "処理済みの録音") and their partial transcripts are dropped. A run in progress
     * notices at its next file boundary. Returns how many files were waiting.
     */
    fun cancelPending(context: Context): Int {
        val dir = audioDir(context.applicationContext) ?: return 0
        if (running.get()) {
            cancelRequested = true
            activeWhisper?.cancelInFlight() // don't wait minutes for the file being transcribed
            return RecordingFiles.pending(dir).size
        }
        return markPendingDone(context.applicationContext, dir)
    }

    private fun markPendingDone(context: Context, dir: File): Int {
        val files = RecordingFiles.pending(dir)
        for (bin in files) {
            RecordingFiles.transcriptCache(bin).delete()
            bin.renameTo(File(bin.parentFile, bin.name + RecordingFiles.DONE_SUFFIX))
        }
        prefs(context).edit().putBoolean(REPLACE_NEXT, false).apply()
        record(context, "cancelled")
        EventLog.add(context, "文字起こしの待機を取り消し: ${files.size} 件を処理済みに戻した")
        return files.size
    }

    /** Starts a run in the background unless one is already running. [manual] ignores the back-off. */
    fun kick(context: Context, manual: Boolean = false) {
        val app = context.applicationContext
        if (manual) prefs(app).edit().putLong("next_attempt_at", 0L).apply()
        if (!running.compareAndSet(false, true)) return
        executor.execute {
            val lock = (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "amuless:transcribe")
            try {
                lock.acquire(WAKELOCK_MS)
                run(app)
            } catch (e: Throwable) {
                Log.e(TAG, "run crashed", e)
                record(app, "error", "予期しないエラー: ${e.javaClass.simpleName}", retryable = true)
            } finally {
                if (lock.isHeld) lock.release()
                cancelRequested = false
                activeWhisper = null
                running.set(false)
            }
        }
    }

    private fun run(context: Context) {
        val dir = audioDir(context) ?: return
        pruneDone(dir)
        val files = RecordingFiles.pending(dir)
        if (files.isEmpty()) return
        if (!AmulessSettings.isConfigured(context)) {
            record(context, "not_configured", "設定(Whisper の URL、memoria の URL・トークン・ノートブック)が未入力です")
            return
        }
        val whisper = chooseWhisper(context)
        activeWhisper = whisper
        // The Amuless VAD server decodes the raw .bin itself: no phone-side decode, ~1/12 of the upload.
        MacDiskMonitor.check(context, whisper) // warns when the Mac is nearly out of disk
        val rawBin = whisper.supportsOpusBin()
        if (rawBin) Log.i(TAG, "server takes raw .bin recordings; skipping the phone-side decode")
        val memoria = MemoriaClient(AmulessSettings.memoriaUrl(context), AmulessSettings.token(context)!!, AmulessSettings.notebookId(context))

        // 1) transcribe every file (cached per file)
        val all = ArrayList<Pair<Long, List<Segment>>>() // startSec to segments
        for (bin in files) {
            if (cancelRequested) { markPendingDone(context, dir); return }
            val start = RecordingFiles.startSec(bin)!!
            val cache = RecordingFiles.transcriptCache(bin)
            val segments = try {
                if (cache.exists()) readCache(cache) else transcribeFile(context, bin, whisper, rawBin).also { writeCache(cache, it) }
            } catch (e: IOException) {
                if (cancelRequested) { markPendingDone(context, dir); return } // aborted on purpose, not a failure
                Log.w(TAG, "transcribe failed for ${bin.name}: ${e.message}")
                val unreachable = e is java.net.ConnectException || e is java.net.SocketTimeoutException || e is java.net.UnknownHostException
                val detail = e.message ?: e.javaClass.simpleName
                logFailure(context, "文字起こしに失敗(${bin.name.takeLast(14)}): $detail")
                record(
                    context, "whisper_failed",
                    if (unreachable) "Whisper サーバー(Mac)につながりません。Tailscale がオンか、Mac が起きているか確認してください。2分ごとに自動でやり直します。($detail)" else detail,
                    retryable = true,
                )
                return
            }
            all.add(start to segments)
        }

        if (cancelRequested) { markPendingDone(context, dir); return }

        // 1b) fix known mishearings from the "置換ワードリスト" note. A missing note or a Memoria hiccup
        //     must not stop the transcript from being saved, so any failure here just skips the step.
        val rules = try {
            memoria.noteTextByTitle(ReplacementList.TITLE)?.let { ReplacementList.parse(it) }.orEmpty()
        } catch (e: MemoriaException) {
            EventLog.add(context, "置換ワードリストを読めませんでした: ${e.message}")
            emptyList()
        }
        if (rules.isNotEmpty()) {
            var total = 0
            for (i in all.indices) {
                val (segs, n) = ReplacementList.apply(rules, all[i].second)
                all[i] = all[i].first to segs
                total += n
            }
            EventLog.add(context, "置換ワードリスト ${rules.size} 件を適用: $total 箇所を置き換えました")
        }

        // 2) one note per recording day (a day runs 04:00-04:00, so the small hours belong to the evening before).
        //    Each day's files are filed as done as soon as its note is written, so a failure on a later day
        //    never makes a retry write an earlier day twice.
        val zone = ZoneId.systemDefault()
        val replace = prefs(context).getBoolean(REPLACE_NEXT, false)
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd")
        val byDay = all.indices.groupBy { ZonedDateTime.ofInstant(Instant.ofEpochSecond(all[it].first), zone).minusHours(NOTE_DAY_CUTOFF_HOUR).toLocalDate() }
        var notes = 0
        for ((day, idxs) in byDay) {
            val withText = idxs.map { all[it] }.filter { it.second.isNotEmpty() }
            if (withText.isNotEmpty()) {
                val first = withText.first().first
                val createdAt = ZonedDateTime.ofInstant(Instant.ofEpochSecond(first), zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                try {
                    memoria.upsertNote(day.format(fmt), NoteHtml.build(withText, zone), createdAt, replace = replace)
                    notes++
                } catch (e: MemoriaException) {
                    Log.w(TAG, "memoria failed: ${e.message}")
                    logFailure(context, "Memoria への投稿に失敗: ${e.message}")
                    record(context, "memoria_failed", e.message.orEmpty(), retryable = e.retryable)
                    return
                }
            }
            // 3) this day is done: keep the audio for a few days, drop the transcript caches
            for (i in idxs) {
                val bin = files[i]
                RecordingFiles.transcriptCache(bin).delete()
                bin.renameTo(File(bin.parentFile, bin.name + RecordingFiles.DONE_SUFFIX))
            }
        }
        prefs(context).edit().putBoolean(REPLACE_NEXT, false).putString("fail_logged", "").apply()
        record(context, if (notes == 0) "no_speech" else "ok")
        EventLog.add(context, "文字起こしが完了: ${files.size} 件、ノート $notes 件")
        Log.i(TAG, "done: ${files.size} file(s), $notes note(s)")
    }

    private fun transcribeFile(context: Context, bin: File, whisper: WhisperClient, rawBin: Boolean): List<Segment> {
        if (rawBin) {
            val segments = whisper.transcribeBin(bin)
            logFileResult(context, bin, null, segments.size, whisper.lastDropped)
            return segments
        }
        val wav = File(context.cacheDir, bin.name + ".wav")
        try {
            val ms = try {
                OpusBinDecoder.decodeToWav(bin, wav)
            } catch (e: Exception) {
                throw IOException("音声のデコードに失敗: ${e.javaClass.simpleName} ${e.message}")
            }
            Log.i(TAG, "decoded ${bin.name}: ${ms / 1000}s")
            if (ms < 1000) return emptyList() // nothing worth sending
            val segments = whisper.transcribe(wav)
            // Per-file result in the event log, so a recording missing from a note can be traced to the
            // step that lost it (decode / Whisper returned nothing / filter dropped it).
            logFileResult(context, bin, ms, segments.size, whisper.lastDropped)
            return segments
        } finally {
            wav.delete()
        }
    }

    private fun logFileResult(context: Context, bin: File, decodedMs: Long?, kept: Int, dropped: Int) {
        val hm = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date((RecordingFiles.startSec(bin) ?: 0L) * 1000))
        val len = if (decodedMs != null) "${decodedMs / 60000}分" else "サーバーでデコード"
        EventLog.add(context, "文字起こし $hm 開始の録音($len): 採用 $kept 件 / 除外 $dropped 件")
    }

    private fun writeCache(file: File, segments: List<Segment>) {
        val arr = JSONArray()
        segments.forEach { arr.put(JSONObject().put("s", it.start).put("e", it.end).put("t", it.text)) }
        file.writeText(arr.toString())
    }

    private fun readCache(file: File): List<Segment> {
        val arr = JSONArray(file.readText())
        return (0 until arr.length()).map { val o = arr.getJSONObject(it); Segment(o.getDouble("s"), o.getDouble("e"), o.getString("t")) }
    }

    private fun pruneDone(dir: File) {
        val cutoff = System.currentTimeMillis() - KEEP_DONE_DAYS * 24 * 3600 * 1000
        (dir.listFiles() ?: emptyArray()).filter { it.name.endsWith(RecordingFiles.DONE_SUFFIX) && it.lastModified() < cutoff }
            .forEach { it.delete() }
    }
}

/** Builds the Memoria note body. Only tags Memoria keeps: h2, p, strong. Text is always escaped. */
object NoteHtml {
    private const val GAP_SEC = 5.0
    private const val MAX_PARAGRAPH_CHARS = 240

    fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    fun build(files: List<Pair<Long, List<Segment>>>, zone: ZoneId): String {
        val hm = DateTimeFormatter.ofPattern("HH:mm")
        val hms = DateTimeFormatter.ofPattern("HH:mm:ss")
        fun at(startSec: Long, offset: Double) = ZonedDateTime.ofInstant(Instant.ofEpochMilli(startSec * 1000 + (offset * 1000).toLong()), zone)
        val sb = StringBuilder()
        for ((startSec, segments) in files) {
            sb.append("<h2>").append(escape(at(startSec, 0.0).format(hm))).append("</h2>")
            var para = StringBuilder()
            var paraStart = -1.0
            var lastEnd = -100.0
            fun flush() {
                if (para.isNotEmpty()) {
                    sb.append("<p><strong>").append(at(startSec, paraStart).format(hms)).append("</strong> ")
                        .append(escape(para.toString())).append("</p>")
                }
                para = StringBuilder(); paraStart = -1.0
            }
            for (seg in segments) {
                if (para.isNotEmpty() && (seg.start - lastEnd > GAP_SEC || para.length > MAX_PARAGRAPH_CHARS)) flush()
                if (para.isEmpty()) paraStart = seg.start
                para.append(seg.text)
                lastEnd = seg.end
            }
            flush()
        }
        return sb.toString()
    }
}
