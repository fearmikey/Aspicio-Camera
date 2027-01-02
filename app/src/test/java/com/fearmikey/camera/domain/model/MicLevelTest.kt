package com.fearmikey.camera.domain.model

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class MicLevelTest {

    private val rate = 48000

    /** [seconds] of a sine at [peakDb] (0 = full scale). */
    private fun sine(seconds: Double, peakDb: Double, hz: Double = 440.0): ShortArray {
        val peak = 32767 * 10.0.pow(peakDb / 20)
        return ShortArray((seconds * rate).toInt()) { (peak * sin(2 * PI * hz * it / rate)).roundToInt().toShort() }
    }

    /** Syllables of 150 ms with gaps: tones and noise, whose loudest samples are at [peakDb]. */
    private fun speech(seconds: Double, peakDb: Double): ShortArray {
        val random = Random(7)
        val raw = DoubleArray((seconds * rate).toInt()) { i ->
            val t = i.toDouble() / rate
            val syllable = (t % 0.25) / 0.15
            val envelope = if (syllable < 1) sin(PI * syllable).pow(2) * (0.4 + 0.6 * abs(sin(t * 1.7))) else 0.0
            val voice = (1..12).sumOf { h -> sin(2 * PI * 130 * h * t + h) / h }
            envelope * (voice + 0.2 * random.nextDouble(-1.0, 1.0))
        }
        val top = raw.maxOf { abs(it) }
        return ShortArray(raw.size) { (raw[it] / top * 32767 * 10.0.pow(peakDb / 20)).roundToInt().toShort() }
    }

    /** Runs [input] through in buffers of [sizes] samples, repeated, telling [seen] each buffer's warning. */
    private fun MicGain.run(input: ShortArray, sizes: List<Int> = listOf(1024), seen: (SoundWarning) -> Unit = {}): ShortArray {
        val result = ShortArray(input.size)
        var at = 0
        var n = 0
        while (at < input.size) {
            val size = minOf(sizes[n++ % sizes.size], input.size - at)
            val out = ShortArray(size)
            process(input.copyOfRange(at, at + size), out, size)
            out.copyInto(result, at)
            seen(warning)
            at += size
        }
        return result
    }

    private fun warnings(gainDb: Int, input: ShortArray, channels: Int = 1): Set<SoundWarning> {
        val seen = mutableSetOf<SoundWarning>()
        MicGain(rate, channels, gainDb).run(input) { seen += it }
        return seen - SoundWarning.NONE
    }

    private fun rms(s: ShortArray): Double = sqrt(s.sumOf { it.toDouble() * it } / s.size)
    private fun gainDb(input: ShortArray, output: ShortArray) = 20 * log10(rms(output) / rms(input))
    private fun peak(s: ShortArray) = s.maxOf { abs(it.toInt()) }

    @Test
    fun zeroLeavesEverySampleAlone() {
        val random = Random(1)
        val input = ShortArray(20001) { random.nextInt(-32768, 32768).toShort() }
        input[0] = Short.MIN_VALUE
        input[1] = Short.MAX_VALUE
        assertArrayEquals(input, MicGain(rate, 2, 0).run(input, listOf(1024, 7, 333)))
    }

    @Test
    fun gainIsWhatTheSliderSays() {
        val input = sine(0.5, -20.0)
        for (db in listOf(-15, -6, 6, 10, 18)) {
            assertEquals("$db dB", db.toDouble(), gainDb(input, MicGain(rate, 1, db).run(input)), 0.05)
        }
    }

    @Test
    fun reducingNeverWraps() {
        val input = shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE, Short.MIN_VALUE, -1, 0, 1)
        val out = MicGain(rate, 1, -1).run(input)
        for (i in input.indices) assertTrue(input[i] * out[i] >= 0 && abs(out[i].toInt()) <= abs(input[i].toInt()))
    }

    @Test
    fun aBoostNeverPassesTheCeilingNorFlipsASample() {
        val random = Random(3)
        val bursts = ShortArray(rate) { if ((it / 3000) % 3 == 0) random.nextInt(-32768, 32768).toShort() else (it % 50).toShort() }
        val inputs = listOf(
            sine(1.0, 0.0), sine(1.0, 0.0, hz = 40.0), sine(1.0, 0.0, hz = 9000.0), bursts, speech(2.0, 0.0),
            ShortArray(5000) { if (it % 2 == 0) Short.MIN_VALUE else Short.MAX_VALUE },
        )
        for (input in inputs) for (db in listOf(1, 6, 10, 20)) for (sizes in listOf(listOf(1024), listOf(1), listOf(480, 17, 2048))) {
            val out = MicGain(rate, 1, db).run(input, sizes)
            assertTrue(peak(out) <= MicGain.CEILING)
            for (i in input.indices) assertTrue("sample $i changed sign", input[i] * out[i] >= 0)
        }
    }

    @Test
    fun theLimiterTurnsDownInsteadOfCuttingPeaksOff() {
        // Cut off, a boosted full-scale sine would be nearly a square wave (rms = peak); limited it stays a sine.
        for (hz in listOf(100.0, 440.0, 3000.0)) for (db in listOf(10, 20)) {
            val out = MicGain(rate, 1, db).run(sine(1.0, 0.0, hz)).copyOfRange(rate / 2, rate)
            assertEquals("$hz Hz, $db dB", 1 / sqrt(2.0), rms(out) / peak(out), 0.02)
        }
    }

    @Test
    fun quietSoundIsBoostedInFullAgainAfterALoudOne() {
        val quiet = sine(2.0, -30.0)
        val out = MicGain(rate, 1, 10).run(sine(0.3, 0.0) + quiet)
        val tail = out.copyOfRange(out.size - rate / 2, out.size)
        assertEquals(10.0, gainDb(quiet.copyOfRange(quiet.size - rate / 2, quiet.size), tail), 0.1)
    }

    @Test
    fun nothingIsDelayed() {
        val input = ShortArray(4096)
        input[2000] = 20000
        val out = MicGain(rate, 1, 10).run(input)
        assertEquals(2000, out.indices.maxBy { abs(out[it].toInt()) })
        assertEquals(1, out.count { it.toInt() != 0 })
    }

    @Test
    fun channelsGetTheSameGain() {
        // Loud left, quiet right: the right one goes down with it, so the stereo image stays.
        val left = sine(1.0, 0.0)
        val right = sine(1.0, -20.0)
        val out = MicGain(rate, 2, 10).run(ShortArray(left.size * 2) { if (it % 2 == 0) left[it / 2] else right[it / 2] })
        val outLeft = ShortArray(left.size) { out[it * 2] }
        val outRight = ShortArray(left.size) { out[it * 2 + 1] }
        assertEquals(20.0, 20 * log10(rms(outLeft) / rms(outRight)), 0.1)
        assertTrue(peak(out) <= MicGain.CEILING)
    }

    @Test
    fun bufferSizesHardlyMatter() {
        val input = speech(2.0, -3.0)
        val whole = MicGain(rate, 1, 8).run(input, listOf(input.size))
        val pieces = MicGain(rate, 1, 8).run(input, listOf(1024, 511, 77))
        assertEquals(rms(whole), rms(pieces), rms(whole) * 0.02)
        // Without the limiter they don't at all.
        assertArrayEquals(MicGain(rate, 1, -7).run(input, listOf(input.size)), MicGain(rate, 1, -7).run(input, listOf(33, 1000)))
    }

    @Test
    fun aSampleOutsideAWholeFrameIsKept() {
        val out = MicGain(rate, 2, 6).run(shortArrayOf(100, 100, 100), listOf(3))
        assertArrayEquals(shortArrayOf(200, 200, 100), out)
    }

    @Test
    fun aBoostThatIsLimitedAllTheTimeWarnsAboutTheLevel() {
        assertEquals(setOf(SoundWarning.LEVEL_TOO_HIGH), warnings(10, sine(2.0, -1.0)))
        assertEquals(setOf(SoundWarning.LEVEL_TOO_HIGH), warnings(10, speech(4.0, -0.5)))
        // The same sound without the boost is fine.
        assertEquals(emptySet<SoundWarning>(), warnings(0, sine(2.0, -1.0)))
    }

    @Test
    fun normalSpeechAndASingleBangDoNotWarn() {
        for (db in listOf(-15, 0, 6, 10)) {
            assertEquals("$db dB", emptySet<SoundWarning>(), warnings(db, speech(6.0, -9.0)))
        }
        assertEquals(emptySet<SoundWarning>(), warnings(10, speech(1.0, -12.0) + sine(0.03, -0.5) + speech(2.0, -12.0)))
    }

    @Test
    fun theLargestBoostSuitsAQuietMicAndWarnsWithANormalOne() {
        val quiet = speech(6.0, -22.0)
        assertEquals(20.0, gainDb(quiet, MicGain(rate, 1, MicLevel.MAX_DB).run(quiet)), 0.1)
        assertEquals(emptySet<SoundWarning>(), warnings(MicLevel.MAX_DB, quiet))
        assertEquals(setOf(SoundWarning.LEVEL_TOO_HIGH), warnings(MicLevel.MAX_DB, speech(6.0, -3.0)))
    }

    @Test
    fun aClippedInputWarnsAboutTheMicAtEveryLevel() {
        val clipped = sine(1.0, 0.0).also { s -> for (i in s.indices) s[i] = (s[i] * 3).coerceIn(-32768, 32767).toShort() }
        // Also with a boost, where the level is too high as well: lowering it doesn't repair the input.
        for (db in listOf(-15, 0, 10, 20)) assertEquals("$db dB", SoundWarning.INPUT_CLIPPED, MicGain(rate, 1, db).also { it.run(clipped) }.warning)
        assertEquals(setOf(SoundWarning.INPUT_CLIPPED), warnings(0, clipped))
    }

    @Test
    fun fullScaleHasToLastAFewSamplesInOneChannel() {
        fun at(vararg samples: Int) = ShortArray(400).also { s -> samples.forEach { s[it] = 32767 } }
        assertEquals(emptySet<SoundWarning>(), warnings(0, at(100, 101)))
        assertEquals(setOf(SoundWarning.INPUT_CLIPPED), warnings(0, at(100, 101, 102)))
        // Next to each other, but in two channels.
        assertEquals(emptySet<SoundWarning>(), warnings(0, at(100, 101, 102, 103), channels = 2))
        // Across the edge of a buffer.
        val gain = MicGain(rate, 1, 0)
        gain.run(at(398, 399), listOf(400))
        assertEquals(SoundWarning.NONE, gain.warning)
        gain.run(at(0), listOf(400))
        assertEquals(SoundWarning.INPUT_CLIPPED, gain.warning)
    }

    @Test
    fun aWarningStaysForTwoSeconds() {
        val gain = MicGain(rate, 1, 0)
        gain.run(ShortArray(10) { 32767 }, listOf(10))
        gain.run(ShortArray((1.9 * rate).toInt()))
        assertEquals(SoundWarning.INPUT_CLIPPED, gain.warning)
        gain.run(ShortArray((0.2 * rate).toInt()))
        assertEquals(SoundWarning.NONE, gain.warning)
    }

    @Test
    fun clamped() {
        assertEquals(20, MicLevel.clamp(99))
        assertEquals(-15, MicLevel.clamp(-99))
    }
}
