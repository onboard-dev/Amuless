package com.friend.ios.limitless

import com.friend.ios.ble.OmiBleManager
import com.friend.ios.batch.LimitlessBatchAudioWriter
import com.friend.ios.amuless.Transcriber

import android.content.Context
import android.os.PowerManager
import android.util.Log
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Native flash-drain engine for the Limitless pendant (Transcribe Later).
 *
 * With batch mode on, the pendant records to its onboard flash (the Dart connector
 * suppresses live streaming). This engine periodically drains that flash with the
 * Flutter engine idle or dead: it queries the storage state (msg21), switches the
 * pendant into download mode (msg8 {1,0}), reassembles the pushed flash pages,
 * appends the extracted opus frames to [LimitlessBatchAudioWriter], and ACKs (msg7)
 * — strictly after an fsync barrier, because an ACK deletes the pendant's copy.
 * When caught up (or stalled) it returns the pendant to record-to-flash ({0,0}).
 *
 * Runs inside [OmiBleForegroundService]; all state is confined to a single-thread
 * executor. Wire codec lives in [LimitlessProtocol] (pure, unit-tested against the
 * golden fixtures shared with the Dart connector).
 */
class LimitlessFlashDrainEngine(
    private val context: Context,
    private val writer: LimitlessBatchAudioWriter,
) {
    companion object {
        private const val TAG = "OmiBle.LimitlessDrain"
        private const val FLUTTER_PREFS = "FlutterSharedPreferences"
        // Amuless: tick once a minute and drain only when DrainSchedule says one is due.
        private const val TICK_MS = 60_000L
        private const val WRITE_GAP_MS = 400L
        private const val WRITE_ATTEMPTS = 4
        private const val RETRY_BACKOFF_MS = 10 * 60_000L
        private const val WAKELOCK_MS = 15 * 60_000L
        private const val FIRST_CYCLE_DELAY_MS = 5_000L
        private const val STATUS_TIMEOUT_MS = 8_000L
        private const val STALL_MS = 30_000L
        private const val STALL_CHECK_MS = 5_000L
        private const val ACK_EVERY_PAGES = 25
        private const val STORAGE_FULL_FRACTION = 0.05
    }

    private enum class Phase { IDLE, AWAITING_STATUS, DRAINING }

    private data class Config(val deviceId: String, val serviceUuid: String, val characteristicUuid: String)

    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "limitless-drain").apply { isDaemon = true }
    }

    // All fields below are executor-confined.
    private var phase = Phase.IDLE
    private var deviceAddress: String? = null
    private var messageIndex = 0
    private var requestId = 0L
    private val fragmentBuffer = mutableMapOf<Int, MutableMap<Int, ByteArray>>()
    private var endPage = 0
    private var startPage = 0
    private var lastProgressPublishedAt = 0L
    private var maxSeenPageIndex = -1
    private var lastAppendedPageIndex = -1
    private var lastAckedPageIndex = -1
    private var pagesSinceAck = 0
    private var lastPageAtMs = 0L
    private var cycleTask: ScheduledFuture<*>? = null
    private var statusTimeoutTask: ScheduledFuture<*>? = null
    private var stallCheckTask: ScheduledFuture<*>? = null
    private var nextAttemptAtMs = 0L
    private var wakeLock: PowerManager.WakeLock? = null

    fun onDeviceReady(address: String) {
        executor.execute {
            val config = loadConfig()
            if (config != null && !config.deviceId.equals(address, ignoreCase = true)) return@execute
            deviceAddress = address
            com.friend.ios.amuless.RecordingMonitor.onConnected(context)
            if (phase != Phase.DRAINING) setBoolPref("pendantDraining", false)
            cycleTask?.cancel(false)
            cycleTask = executor.scheduleWithFixedDelay({ maybeRunCycle() }, FIRST_CYCLE_DELAY_MS, TICK_MS, TimeUnit.MILLISECONDS)
            DrainSchedule.arm(context)
        }
    }

    fun onDeviceDisconnected(address: String) {
        executor.execute {
            if (!address.equals(deviceAddress, ignoreCase = true)) return@execute
            cycleTask?.cancel(false)
            cycleTask = null
            resetDrainState("disconnected")
            deviceAddress = null
            messageIndex = 0
            requestId = 0
            writer.stop("ble_disconnected")
        }
    }

    fun stop(reason: String) {
        executor.execute {
            cycleTask?.cancel(false)
            cycleTask = null
            resetDrainState(reason)
        }
        writer.stop(reason)
    }

    fun handleCharacteristic(address: String, serviceUuid: String, characteristicUuid: String, value: ByteArray) {
        val config = loadConfig() ?: return
        if (!config.deviceId.equals(address, ignoreCase = true)) return
        if (!config.serviceUuid.equals(serviceUuid, ignoreCase = true)) return
        if (!config.characteristicUuid.equals(characteristicUuid, ignoreCase = true)) return
        executor.execute { processPacket(value) }
    }

    // ── Cycle (executor) ──

    /** Called by the daily alarm and by "drain now": re-evaluate immediately. */
    fun tick() {
        executor.execute { maybeRunCycle() }
    }

    private fun maybeRunCycle() {
        if (deviceAddress == null || phase != Phase.IDLE) return
        com.friend.ios.amuless.RecordingMonitor.check(context)
        val now = System.currentTimeMillis()
        // Recordings waiting from an earlier run (e.g. the server was unreachable): retry after the back-off.
        if (Transcriber.shouldRetry(context, now)) Transcriber.kick(context)
        if (now < nextAttemptAtMs) return
        if (!DrainSchedule.isDue(context, now)) return
        runCycle()
    }

    private fun acquireWakeLock() {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val lock = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "amuless:drain").also { wakeLock = it }
            if (!lock.isHeld) lock.acquire(WAKELOCK_MS)
        } catch (e: Exception) {
            Log.w(TAG, "wake lock failed: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
    }

    private fun runCycle() {
        val address = deviceAddress ?: return
        if (phase != Phase.IDLE) return
        val config = loadConfig()
        if (config == null) {
            writer.stop("batch_disabled")
            return
        }
        if (!config.deviceId.equals(address, ignoreCase = true)) return

        phase = Phase.AWAITING_STATUS
        acquireWakeLock()
        write(address, LimitlessProtocol.encodeSetCurrentTime(messageIndex++, ++requestId, System.currentTimeMillis()))
        // A second write right behind the first is rejected as "busy" (201) on some phones, which left
        // the status request unsent and the drain timing out; give the stack a moment between them.
        val statusRequest = LimitlessProtocol.encodeGetDeviceStatus(messageIndex++, ++requestId)
        executor.schedule({ write(address, statusRequest) }, WRITE_GAP_MS, TimeUnit.MILLISECONDS)
        statusTimeoutTask?.cancel(false)
        statusTimeoutTask = executor.schedule({
            if (phase == Phase.AWAITING_STATUS) {
                Log.w(TAG, "storage status timed out — retrying later")
                phase = Phase.IDLE
                nextAttemptAtMs = System.currentTimeMillis() + 2 * 60_000L
                DrainSchedule.markFailed(context, "status_timeout")
                releaseWakeLock()
            }
        }, STATUS_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private fun processPacket(data: ByteArray) {
        if (phase == Phase.AWAITING_STATUS) {
            LimitlessProtocol.parseDeviceStatus(data)?.let { onStorageState(it) }
        }

        val packet = LimitlessProtocol.parseBlePacket(data) ?: return
        fragmentBuffer.getOrPut(packet.index) { mutableMapOf() }[packet.seq] = packet.payload
        val fragments = fragmentBuffer[packet.index] ?: return
        if (fragments.size != packet.numFrags) return

        var totalSize = 0
        for (i in 0 until packet.numFrags) {
            totalSize += fragments[i]?.size ?: 0
        }
        val complete = ByteArray(totalSize)
        var offset = 0
        for (i in 0 until packet.numFrags) {
            val fragment = fragments[i] ?: continue
            fragment.copyInto(complete, offset)
            offset += fragment.size
        }
        fragmentBuffer.remove(packet.index)
        com.friend.ios.amuless.ButtonProbe.onMessage(context, complete, phase == Phase.DRAINING)
        LimitlessProtocol.parseBatteryPercent(complete)?.let { DrainSchedule.setBattery(context, it) }
        if (LimitlessProtocol.isStorageUpdate(complete)) {
            com.friend.ios.amuless.RecordingMonitor.onStorageUpdate(context)
            LimitlessProtocol.parseStorageUpdate(complete)?.let { publishCapacity(it) }
        }

        if (phase == Phase.DRAINING) {
            for (page in LimitlessProtocol.parsePendantMessage(complete)) {
                processFlashPage(page)
            }
        }
    }

    private fun onStorageState(state: LimitlessProtocol.StorageState) {
        publishStorageState(state)
        if (phase != Phase.AWAITING_STATUS) return
        statusTimeoutTask?.cancel(false)

        val pageCount = state.newestFlashPage - state.oldestFlashPage + 1
        if (state.newestFlashPage < state.oldestFlashPage || pageCount <= 0) {
            phase = Phase.IDLE
            DrainSchedule.markDone(context, "nothing_to_drain")
            writer.stop("drain_done")
            Transcriber.kick(context)
            releaseWakeLock()
            return
        }

        val address = deviceAddress ?: run { phase = Phase.IDLE; return }
        fragmentBuffer.clear()
        endPage = state.newestFlashPage
        startPage = state.oldestFlashPage
        DrainSchedule.setProgress(context, 0, pageCount)
        maxSeenPageIndex = -1
        lastAppendedPageIndex = -1
        lastAckedPageIndex = -1
        pagesSinceAck = 0
        lastPageAtMs = System.currentTimeMillis()
        phase = Phase.DRAINING
        setBoolPref("pendantDraining", true)
        Log.i(TAG, "drain start: pages ${state.oldestFlashPage}..${state.newestFlashPage} ($pageCount)")
        com.friend.ios.amuless.EventLog.add(context, "取り込み開始: $pageCount ページ")
        write(address, LimitlessProtocol.encodeDownloadFlashPages(messageIndex++, ++requestId, batchMode = true, realTime = false))

        stallCheckTask?.cancel(false)
        stallCheckTask = executor.scheduleWithFixedDelay({
            if (phase == Phase.DRAINING && System.currentTimeMillis() - lastPageAtMs > STALL_MS) {
                finishDrain("stall")
            }
        }, STALL_CHECK_MS, STALL_CHECK_MS, TimeUnit.MILLISECONDS)
    }

    private fun processFlashPage(page: LimitlessProtocol.FlashPage) {
        lastPageAtMs = System.currentTimeMillis()
        val index = page.index ?: return

        if (page.opusFrames.isNotEmpty()) {
            if (!writer.append(page.opusFrames, page.timestampMs)) {
                Log.w(TAG, "append failed (storage guard?) — pausing drain without ACKing unwritten pages")
                finishDrain("append_failed")
                return
            }
        }
        lastAppendedPageIndex = maxOf(lastAppendedPageIndex, index)
        maxSeenPageIndex = maxOf(maxSeenPageIndex, index)
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastProgressPublishedAt > 1_000) {
            lastProgressPublishedAt = nowMs
            DrainSchedule.setProgress(context, (maxSeenPageIndex - startPage + 1).coerceAtLeast(0), endPage - startPage + 1)
        }
        pagesSinceAck++

        if (pagesSinceAck >= ACK_EVERY_PAGES) {
            if (!ackWritten()) {
                finishDrain("fsync_failed")
                return
            }
        }
        if (maxSeenPageIndex >= endPage) {
            finishDrain("caught_up")
        }
    }

    /** fsync barrier, then ACK everything appended so far. Never ACKs unwritten pages.
     *  On a failed barrier the watermark rolls back to the last ACK — a later ACK is
     *  up-to-index and would otherwise cover the unconfirmed pages — and the caller
     *  must end the drain so those pages redeliver next cycle. */
    private fun ackWritten(): Boolean {
        val address = deviceAddress ?: return true
        if (lastAppendedPageIndex <= lastAckedPageIndex) return true
        if (!writer.sync()) {
            Log.w(TAG, "fsync failed — dropping ACK watermark, pages redrain next cycle")
            lastAppendedPageIndex = lastAckedPageIndex
            return false
        }
        write(address, LimitlessProtocol.encodeAcknowledgeProcessedData(messageIndex++, ++requestId, lastAppendedPageIndex))
        lastAckedPageIndex = lastAppendedPageIndex
        pagesSinceAck = 0
        return true
    }

    private fun finishDrain(reason: String) {
        com.friend.ios.amuless.EventLog.add(context, "取り込み終了($reason)")
        if (phase != Phase.DRAINING) return
        stallCheckTask?.cancel(false)
        stallCheckTask = null
        ackWritten()
        val address = deviceAddress
        // Return the pendant to record-to-flash — unless batch mode was turned off
        // mid-drain, in which case the Dart connector owns the mode ({0,1}) and a
        // late {0,0} here would silently stop realtime streaming.
        if (address != null && loadConfig() != null) {
            write(address, LimitlessProtocol.encodeDownloadFlashPages(messageIndex++, ++requestId, batchMode = false, realTime = false))
        }
        phase = Phase.IDLE
        setBoolPref("pendantDraining", false)
        DrainSchedule.setProgress(context, 0, 0)
        if (reason == "caught_up") {
            DrainSchedule.markDone(context, "ok")
            writer.stop("drain_done") // finalize the open .bin so it can be transcribed
            Transcriber.kick(context)
        } else {
            nextAttemptAtMs = System.currentTimeMillis() + RETRY_BACKOFF_MS
            DrainSchedule.markFailed(context, reason)
        }
        releaseWakeLock()
        Log.i(TAG, "drain finished ($reason): appended<=$lastAppendedPageIndex acked<=$lastAckedPageIndex end=$endPage")
    }

    private fun resetDrainState(reason: String) {
        statusTimeoutTask?.cancel(false)
        stallCheckTask?.cancel(false)
        statusTimeoutTask = null
        stallCheckTask = null
        fragmentBuffer.clear()
        if (phase == Phase.DRAINING) {
            Log.i(TAG, "drain aborted ($reason): acked<=$lastAckedPageIndex")
            setBoolPref("pendantDraining", false)
            DrainSchedule.setProgress(context, 0, 0)
        }
        phase = Phase.IDLE
        releaseWakeLock()
    }

    // ── IO helpers ──

    private fun write(address: String, data: ByteArray, attempt: Int = 1) {
        OmiBleManager.instance.writeCharacteristic(
            address,
            limitlessServiceUuid(),
            limitlessTxCharUuid(),
            data,
        ) { result ->
            result.exceptionOrNull()?.let {
                Log.w(TAG, "TX write failed (attempt $attempt): ${it.message}")
                if (attempt < WRITE_ATTEMPTS) {
                    executor.schedule({ write(address, data, attempt + 1) }, WRITE_GAP_MS, TimeUnit.MILLISECONDS)
                }
            }
        }
    }

    private fun limitlessServiceUuid() = "632de001-604c-446b-a80f-7963e950f3fb"

    private fun limitlessTxCharUuid() = "632de002-604c-446b-a80f-7963e950f3fb"

    private var lastCapacityLogged = ""

    /** Capacity only (never the page count): the periodic update may not carry the page range. */
    private fun publishCapacity(state: LimitlessProtocol.StorageState) {
        if (state.totalCapturePages <= 0 || state.freeCapturePages < 0 || state.freeCapturePages > state.totalCapturePages) return
        val hasRange = state.newestFlashPage > 0 && state.newestFlashPage >= state.oldestFlashPage
        try {
            val e = prefs().edit()
                .putLong("flutter.pendantTotalPages", state.totalCapturePages.toLong())
                .putLong("flutter.pendantFreePages", state.freeCapturePages.toLong())
            // "未取得" was only refreshed when a drain started, so it went stale between drains.
            if (hasRange) e.putLong("flutter.pendantPagesStored", (state.newestFlashPage - state.oldestFlashPage + 1).toLong())
            e.apply()
        } catch (_: Exception) {
        }
        val sig = "${state.freeCapturePages}/${state.totalCapturePages}/${state.oldestFlashPage}/${state.newestFlashPage}"
        if (sig != lastCapacityLogged) {
            lastCapacityLogged = sig
            com.friend.ios.amuless.EventLog.add(
                context,
                "ペンダント(定期報告): 空き ${state.freeCapturePages} / 総数 ${state.totalCapturePages} / ページ範囲 ${state.oldestFlashPage}〜${state.newestFlashPage}",
            )
        }
    }

    private fun publishStorageState(state: LimitlessProtocol.StorageState) {
        val pageCount = (state.newestFlashPage - state.oldestFlashPage + 1).coerceAtLeast(0)
        try {
            val editor = prefs().edit()
            editor.putLong("flutter.pendantPagesStored", pageCount.toLong())
            editor.putLong("flutter.pendantTotalPages", state.totalCapturePages.toLong())
            editor.putLong("flutter.pendantFreePages", state.freeCapturePages.toLong())
            val sig = "${state.freeCapturePages}/${state.totalCapturePages}"
            if (sig != lastCapacityLogged) {
                lastCapacityLogged = sig
                com.friend.ios.amuless.EventLog.add(context, "ペンダントの空きページ ${state.freeCapturePages} / 総ページ ${state.totalCapturePages}")
            }
            if (state.totalCapturePages > 0) {
                val almostFull = state.freeCapturePages < state.totalCapturePages * STORAGE_FULL_FRACTION
                editor.putBoolean("flutter.pendantStorageAlmostFull", almostFull)
            }
            editor.apply()
        } catch (_: Exception) {
        }
    }

    private fun setBoolPref(key: String, value: Boolean) {
        try {
            prefs().edit().putBoolean("flutter.$key", value).apply()
        } catch (_: Exception) {
        }
    }

    // ── Config ──

    private fun loadConfig(): Config? {
        if (prefValue("batchModeEnabled") != true) return null
        val raw = prefValue("nativeBleStreamConfig") as? String ?: return null
        if (raw.isEmpty()) return null
        return try {
            val json = JSONObject(raw)
            if (json.optString("deviceType") != "limitless") return null
            val deviceId = json.optString("deviceId")
            val serviceUuid = json.optString("serviceUuid").lowercase(Locale.US)
            val characteristicUuid = json.optString("characteristicUuid").lowercase(Locale.US)
            if (deviceId.isEmpty() || serviceUuid.isEmpty() || characteristicUuid.isEmpty()) return null
            Config(deviceId, serviceUuid, characteristicUuid)
        } catch (_: Exception) {
            null
        }
    }

    private fun prefs() = context.getSharedPreferences(FLUTTER_PREFS, Context.MODE_PRIVATE)

    private fun prefValue(key: String): Any? = prefs().all["flutter.$key"]
}
