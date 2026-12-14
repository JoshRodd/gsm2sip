package com.callagent.gateway.rtp

import android.util.Log
import com.callagent.gateway.RootShell
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The caller's key presses, as the mobile network reports them.
 *
 * On a VoLTE call a key press does not travel as sound.  The network carries
 * it as a telephone-event and the phone's IMS stack hands it to Android's
 * telephony code as a digit; nothing is added to the call audio, so there is
 * no tone for [DtmfToneTracker] to find (measured on a Pixel 7, 2026-12-12:
 * twelve keys pressed, twelve digits reported, no tone in the capture).
 *
 * Android does not pass these digits on to a dialer app.  The telephony
 * process does log each one, in the radio log:
 *
 *     ImsPhoneCallTracker: [1] onCallSessionDtmfReceived digit=5
 *
 * and with root that log can be followed for the length of a call.  The line
 * comes from AOSP's ImsPhoneCallTracker, not from a vendor's modem software,
 * so the wording is the same wherever the phone's IMS stack reports received
 * digits at all.  One line arrives per key, after the key has ended.
 */
object ImsDtmfLog {
    private val LINE = Regex("""onCallSessionDtmfReceived\s+digit=(\S)""")
    private const val KEYS = "0123456789*#ABCD"

    /** The key a radio-log line reports, or null if it reports none. */
    fun digit(line: String): Char? {
        val c = LINE.find(line)?.groupValues?.get(1)?.firstOrNull()?.uppercaseChar() ?: return null
        return if (c in KEYS) c else null
    }

    /**
     * Follow the radio log from [since] (logcat's "MM-DD HH:MM:SS.mmm") on,
     * that one tag only, message text only.  The shell's pid goes out first,
     * and logcat then replaces the shell, so that pid is logcat's.
     */
    fun command(since: String): String =
        "echo gsm2sip-pid:\$\$; exec logcat -b radio -v raw -T '$since' ImsPhoneCallTracker:D '*:S'"

    fun timestamp(now: Date = Date()): String =
        SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(now)
}

/** Follows the radio log as root and reports each key the network delivers. */
class ImsDtmfSource(private val onDigit: (Char) -> Unit) {
    @Volatile private var proc: Process? = null
    @Volatile private var pid = 0
    @Volatile private var stopped = false

    fun start() {
        Thread({
            try {
                // Only what is logged from now on: an old line must not be
                // replayed into a new call.
                val p = Runtime.getRuntime().exec(arrayOf("su", "-c", ImsDtmfLog.command(ImsDtmfLog.timestamp())))
                proc = p
                if (stopped) { kill(); return@Thread }
                p.inputStream.bufferedReader().forEachLine { line ->
                    if (line.startsWith("gsm2sip-pid:")) {
                        pid = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        Log.i(TAG, "Following the radio log for network DTMF (pid $pid)")
                    } else if (!stopped) {
                        ImsDtmfLog.digit(line)?.let(onDigit)
                    }
                }
                if (!stopped) Log.w(TAG, "Radio log reader ended; network DTMF will not be seen")
            } catch (e: Exception) {
                if (!stopped) Log.w(TAG, "Radio log reader failed: ${e.message}")
            }
        }, "ims-dtmf").start()
    }

    fun stop() {
        if (stopped) return
        stopped = true
        Thread({ kill() }, "ims-dtmf-stop").start()
    }

    private fun kill() {
        val id = pid
        if (id > 0) RootShell.exec("kill $id 2>/dev/null; true")
        try { proc?.destroy() } catch (_: Exception) {}
    }

    private companion object {
        const val TAG = "ImsDtmf"
    }
}
