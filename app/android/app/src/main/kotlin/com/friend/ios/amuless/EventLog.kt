package com.friend.ios.amuless

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A small persistent log of things that explain why monitoring stopped or resumed: service start/stop,
 * BLE connect/disconnect, memory warnings, drain results, and (on the next start) why Android
 * ended the previous process (see [Diagnostics]). Shown in the app under Settings.
 */
object EventLog {
    private const val FILE = "amuless_events.log"
    /** Roomy on purpose: the periodic reports used to push a whole night out of a 300-line log. */
    private const val MAX_LINES = 3000
    private val lock = Any()
    private val fmt get() = SimpleDateFormat("MM/dd HH:mm:ss", Locale.US)

    fun add(c: Context, text: String, at: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            try {
                val f = java.io.File(c.filesDir, FILE)
                val old = if (f.exists()) f.readLines() else emptyList()
                val body = (old + "${fmt.format(Date(at))} $text").takeLast(MAX_LINES).joinToString("\n") + "\n"
                f.writeText(body)
                // A copy in the app's external files folder, so it can be read with `adb pull` (release builds
                // have no run-as). Not shared with other apps.
                c.getExternalFilesDir(null)?.let { java.io.File(it, "logs").apply { mkdirs() }.resolve("amuless_events.log").writeText(body) }
            } catch (_: Exception) {
            }
        }
    }

    fun lines(c: Context): List<String> = synchronized(lock) {
        try {
            java.io.File(c.filesDir, FILE).takeIf { it.exists() }?.readLines().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun clear(c: Context) = synchronized(lock) { java.io.File(c.filesDir, FILE).delete() }
}
