package xyz.exoticnodes.earpiece

import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** In-memory ring buffer; records routing state only, never audio or microphone data. */
object DiagnosticLog {
    private const val MAX_ENTRIES = 600
    private val entries = ArrayDeque<String>()

    @Synchronized
    fun add(message: String) {
        val wall = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val elapsed = SystemClock.elapsedRealtime()
        entries.addLast("$wall  +${elapsed}ms  $message")
        while (entries.size > MAX_ENTRIES) entries.removeFirst()
    }

    @Synchronized
    fun snapshot(): String = buildString {
        appendLine("Earpiece diagnostics")
        appendLine("Entries: ${entries.size} (newest retained; max $MAX_ENTRIES)")
        appendLine("No audio or microphone content is recorded.")
        appendLine()
        entries.forEach { appendLine(it) }
    }
}
