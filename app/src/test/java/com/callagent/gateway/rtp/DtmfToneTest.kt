package com.callagent.gateway.rtp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class DtmfToneTest {
    private val rates = intArrayOf(8000, 16000, 32000, 48000)
    private val keys = "1234567890*#ABCD"

    private fun pcm(n: Int, f: (Int) -> Double) = ByteArray(n * 2).also {
        for (i in 0 until n) {
            val v = f(i).toInt().coerceIn(-32768, 32767)
            it[i * 2] = v.toByte()
            it[i * 2 + 1] = (v shr 8).toByte()
        }
    }

    private fun mix(a: ByteArray, b: ByteArray) = pcm(a.size / 2) { i ->
        fun s(x: ByteArray) = ((x[i * 2 + 1].toInt() shl 8) or (x[i * 2].toInt() and 0xFF)).toDouble()
        s(a) + s(b)
    }

    /** Run [audio] through a tracker in 20 ms frames; return the digits and their durations. */
    private fun run(rate: Int, audio: ByteArray): List<Pair<Char, Int>> {
        val t = DtmfToneTracker(rate)
        val frame = rate / 50 * 2
        val out = mutableListOf<Pair<Char, Int>>()
        var i = 0
        while (i + frame <= audio.size) {
            val e = t.feed(audio.copyOfRange(i, i + frame))
            if (e is DtmfToneTracker.Event.End) out.add(e.digit to e.durationMs)
            i += frame
        }
        return out
    }

    private fun silence(rate: Int, ms: Int) = ByteArray(rate * ms / 1000 * 2)
    private fun tone(rate: Int, d: Char, ms: Int, amp: Int = 6000, twist: Double = 0.0) =
        DtmfTone.synth(d, rate, 0, rate * ms / 1000, amp, twist)

    @Test
    fun everyKeyIsRecognisedAtEveryRate() {
        for (rate in rates) {
            val det = DtmfFrameDetector(rate)
            for (k in keys) {
                // 20 ms frames taken from different points in the tone
                for (offset in intArrayOf(0, 37, rate / 50, rate / 7)) {
                    val frame = DtmfTone.synth(k, rate, offset, rate / 50)
                    assertEquals("rate $rate key $k offset $offset", k, det.detect(frame))
                }
                // and a 10 ms frame, in case capture ever runs that short
                assertEquals("rate $rate key $k 10ms", k, det.detect(DtmfTone.synth(k, rate, 11, rate / 100)))
            }
        }
    }

    @Test
    fun aSequenceComesOutInOrderWithNoExtras() {
        for (rate in rates) {
            var audio = silence(rate, 200)
            for (k in keys) audio += tone(rate, k, 100) + silence(rate, 100)
            val got = run(rate, audio)
            assertEquals("rate $rate", keys, got.map { it.first }.joinToString(""))
            // 100 ms tone, confirmed after 40: the reported length is what was left
            assertTrue("rate $rate durations ${got.map { it.second }}", got.all { it.second in 40..80 })
        }
    }

    @Test
    fun aRepeatedKeyIsTwoPresses() {
        val rate = 48000
        val audio = silence(rate, 100) + tone(rate, '5', 80) + silence(rate, 60) + tone(rate, '5', 80) + silence(rate, 100)
        assertEquals("55", run(rate, audio).map { it.first }.joinToString(""))
    }

    @Test
    fun levelTwistAndNoiseAreTolerated() {
        val rnd = Random(1)
        for (rate in rates) {
            // quiet, loud, and each tone 6 dB above the other
            for ((amp, twist) in listOf(400 to 0.0, 14000 to 0.0, 4000 to 6.0, 6000 to -6.0)) {
                val audio = silence(rate, 100) + tone(rate, '7', 120, amp, twist) + silence(rate, 100)
                assertEquals("rate $rate amp $amp twist $twist", "7", run(rate, audio).map { it.first }.joinToString(""))
            }
            // noise 15 dB below the tone
            val clean = silence(rate, 100) + tone(rate, '#', 120) + silence(rate, 100)
            val noisy = mix(clean, pcm(clean.size / 2) { rnd.nextDouble(-1.0, 1.0) * 2600 })
            assertEquals("rate $rate noisy", "#", run(rate, noisy).map { it.first }.joinToString(""))
        }
    }

    @Test
    fun aToneTooShortToBeAKeyPressIsIgnored() {
        for (rate in rates) {
            val audio = silence(rate, 100) + tone(rate, '3', 20) + silence(rate, 100)
            assertTrue("rate $rate", run(rate, audio).isEmpty())
        }
    }

    @Test
    fun thingsThatAreNotKeyPressesAreIgnored() {
        val rnd = Random(7)
        for (rate in rates) {
            val n = rate * 2   // two seconds
            val cases = mapOf(
                "silence" to ByteArray(n * 2),
                "white noise" to pcm(n) { rnd.nextDouble(-1.0, 1.0) * 8000 },
                // one DTMF frequency on its own
                "single row tone" to pcm(n) { 6000 * sin(2 * PI * 770 * it / rate) },
                "single column tone" to pcm(n) { 6000 * sin(2 * PI * 1336 * it / rate) },
                // two rows, or two columns: not a key
                "two rows" to pcm(n) { 5000 * (sin(2 * PI * 697 * it / rate) + sin(2 * PI * 852 * it / rate)) },
                // dial tone and ringback
                "dial tone" to pcm(n) { 5000 * (sin(2 * PI * 350 * it / rate) + sin(2 * PI * 440 * it / rate)) },
                "ringback" to pcm(n) { 5000 * (sin(2 * PI * 440 * it / rate) + sin(2 * PI * 480 * it / rate)) },
                // a voice-like buzz: 140 Hz fundamental with many harmonics
                "voiced buzz" to pcm(n) { i -> (1..25).sumOf { h -> 1500.0 / h * sin(2 * PI * 140 * h * i / rate) } },
                // a tone sweeping through the whole DTMF band
                "sweep" to pcm(n) { i -> 6000 * sin(2 * PI * (500.0 + 700.0 * i / n) * i / rate) },
                // a real key, but far too quiet to have come from the network
                "inaudible key" to DtmfTone.synth('5', rate, 0, n, 60)
            )
            for ((name, audio) in cases) {
                assertTrue("rate $rate: $name gave ${run(rate, audio)}", run(rate, audio).isEmpty())
            }
        }
    }

    @Test
    fun aKeyMixedWithLoudSpeechLikeSoundIsNotClaimed() {
        // Tone and buzz at similar level: the tones no longer hold the frame.
        val rate = 16000
        val n = rate / 2
        val buzz = pcm(n) { i -> (1..25).sumOf { h -> 6000.0 / h * sin(2 * PI * 140 * h * i / rate) } }
        val det = DtmfFrameDetector(rate)
        val frame = mix(DtmfTone.synth('1', rate, 0, n, 2500), buzz).copyOfRange(0, rate / 50 * 2)
        assertNull(det.detect(frame))
    }

    @Test
    fun oneDamagedFrameDoesNotSplitAKeyPress() {
        val rate = 8000
        val audio = silence(rate, 100) + tone(rate, '9', 60) + silence(rate, 20) +
            DtmfTone.synth('9', rate, rate * 80 / 1000, rate * 60 / 1000) + silence(rate, 100)
        assertEquals("9", run(rate, audio).map { it.first }.joinToString(""))
    }
}
