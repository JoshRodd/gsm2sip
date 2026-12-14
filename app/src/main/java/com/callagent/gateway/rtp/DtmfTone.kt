package com.callagent.gateway.rtp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * DTMF from the GSM side: finding key presses in the caller's audio.
 *
 * The phone never says that the far end pressed a key; the digit exists only
 * as a tone in the downlink.  This finds it there so it can be passed to the
 * SIP side as data (RFC 4733 events or SIP INFO) rather than left for the PBX
 * to pick out of the audio, which Asterisk does poorly above 8 kHz.
 *
 * Works on 16-bit little-endian mono PCM at any sample rate: every threshold
 * is a ratio or a duration, and the tone frequencies are given in Hz.
 *
 * Plain Kotlin with no Android dependency, so it is unit-tested on the JVM.
 */
object DtmfTone {
    val ROWS = doubleArrayOf(697.0, 770.0, 852.0, 941.0)
    val COLS = doubleArrayOf(1209.0, 1336.0, 1477.0, 1633.0)
    private val KEYS = arrayOf("123A", "456B", "789C", "*0#D")

    fun key(row: Int, col: Int): Char = KEYS[row][col]

    /** Row and column of a key, or null if it is not on the pad. */
    fun position(c: Char): Pair<Int, Int>? {
        for (r in 0..3) {
            val i = KEYS[r].indexOf(c.uppercaseChar())
            if (i >= 0) return r to i
        }
        return null
    }

    /**
     * [samples] samples of the tone for [digit] as PCM, starting [offset]
     * samples into the tone so consecutive frames join without a click.
     * For tests and for the debug injection in RtpSession.
     */
    fun synth(digit: Char, sampleRate: Int, offset: Int, samples: Int, amplitude: Int = 6000,
              twistDb: Double = 0.0): ByteArray {
        val (r, c) = position(digit) ?: return ByteArray(samples * 2)
        val colGain = Math.pow(10.0, twistDb / 20.0)
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val t = (offset + i).toDouble() / sampleRate
            val v = (amplitude * (sin(2 * PI * ROWS[r] * t) + colGain * sin(2 * PI * COLS[c] * t)))
                .toInt().coerceIn(-32768, 32767)
            out[i * 2] = v.toByte()
            out[i * 2 + 1] = (v shr 8).toByte()
        }
        return out
    }
}

/**
 * Decides, one frame at a time, whether a frame is a DTMF tone and which.
 *
 * Eight Goertzel filters measure the power at the four row and four column
 * frequencies.  A frame is a digit when one row and one column stand out and
 * between them hold most of the frame's energy, which is what separates a
 * key press from speech that happens to have power near those frequencies.
 */
class DtmfFrameDetector(private val sampleRate: Int) {
    private val coeff = DoubleArray(8) { 2 * cos(2 * PI * freq(it) / sampleRate) }
    private val power = DoubleArray(8)

    private fun freq(i: Int) = if (i < 4) DtmfTone.ROWS[i] else DtmfTone.COLS[i - 4]

    /** The key this frame carries, or null. */
    fun detect(pcm: ByteArray, length: Int = pcm.size): Char? {
        val n = length / 2
        // Under 10 ms the filters cannot tell neighbouring rows apart.
        if (n < sampleRate / 100) return null

        val s1 = DoubleArray(8)
        val s2 = DoubleArray(8)
        var energy = 0.0
        for (i in 0 until n) {
            val x = ((pcm[i * 2 + 1].toInt() shl 8) or (pcm[i * 2].toInt() and 0xFF)).toDouble()
            energy += x * x
            for (k in 0 until 8) {
                val s0 = x + coeff[k] * s1[k] - s2[k]
                s2[k] = s1[k]
                s1[k] = s0
            }
        }
        // Too quiet to be a key press from the network (about -45 dBFS).
        if (energy / n < MIN_MEAN_SQUARE) return null

        // Scaled so that a pure tone's figure equals the frame's energy.
        for (k in 0 until 8) {
            power[k] = (s1[k] * s1[k] + s2[k] * s2[k] - coeff[k] * s1[k] * s2[k]) * 2 / n
        }
        val row = strongest(0)
        val col = strongest(4)
        val pr = power[row]
        val pc = power[col]

        // The two tones together are most of what is in the frame.
        if (pr + pc < energy * MIN_TONE_SHARE) return null
        // Neither tone dwarfs the other ("twist").
        if (pr > pc * MAX_TWIST || pc > pr * MAX_TWIST) return null
        // And no second row or column is close behind the first.
        for (k in 0 until 4) if (k != row && power[k] > pr * MAX_OTHER) return null
        for (k in 4 until 8) if (k != col && power[k] > pc * MAX_OTHER) return null

        return DtmfTone.key(row, col - 4)
    }

    private fun strongest(from: Int): Int {
        var best = from
        for (k in from + 1 until from + 4) if (power[k] > power[best]) best = k
        return best
    }

    companion object {
        private const val MIN_MEAN_SQUARE = 180.0 * 180.0
        private const val MIN_TONE_SHARE = 0.65
        private const val MAX_TWIST = 8.0      // 9 dB either way
        private const val MAX_OTHER = 0.20     // 7 dB below the winner
    }
}

/**
 * Turns per-frame decisions into key presses with a beginning and an end.
 *
 * A digit begins once [ON_MS] of consecutive frames agree on it, which keeps
 * a stray frame of speech from registering, and ends once [OFF_MS] of frames
 * no longer carry it, which rides over a single damaged frame mid-tone.  No
 * audio is delayed for this: the caller of [feed] learns of a digit that
 * much after it started.
 */
class DtmfToneTracker(sampleRate: Int) {
    private val detector = DtmfFrameDetector(sampleRate)
    private val bytesPerMs = sampleRate * 2 / 1000.0

    sealed class Event {
        data class Begin(val digit: Char) : Event()
        /** [durationMs] counts from when the digit was confirmed. */
        data class End(val digit: Char, val durationMs: Int) : Event()
    }

    /** The digit in progress, once confirmed; null otherwise. */
    var active: Char? = null
        private set

    private var candidate: Char? = null
    private var candidateMs = 0.0
    private var missingMs = 0.0
    private var activeMs = 0.0

    /** Feed one frame.  At most one event comes back per frame. */
    fun feed(pcm: ByteArray, length: Int = pcm.size): Event? {
        val ms = length / bytesPerMs
        val seen = detector.detect(pcm, length)
        val cur = active
        if (cur != null) {
            activeMs += ms
            if (seen == cur) {
                missingMs = 0.0
            } else {
                missingMs += ms
                if (missingMs >= OFF_MS) {
                    active = null
                    // A different key straight after starts its own count.
                    candidate = seen
                    candidateMs = if (seen != null) ms else 0.0
                    return Event.End(cur, (activeMs - missingMs).toInt().coerceAtLeast(0))
                }
            }
            return null
        }
        if (seen == null) {
            candidate = null
            candidateMs = 0.0
            return null
        }
        if (seen == candidate) candidateMs += ms else { candidate = seen; candidateMs = ms }
        if (candidateMs >= ON_MS) {
            active = seen
            activeMs = 0.0
            missingMs = 0.0
            candidate = null
            candidateMs = 0.0
            return Event.Begin(seen)
        }
        return null
    }

    companion object {
        /** Agreement needed before a digit counts: two 20 ms frames. */
        const val ON_MS = 40
        /** Absence needed before it is over: two 20 ms frames. */
        const val OFF_MS = 40
    }
}
