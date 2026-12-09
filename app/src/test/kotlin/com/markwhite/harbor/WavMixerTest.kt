package com.markwhite.harbor

import com.markwhite.harbor.data.WavMixer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class WavMixerTest {
    @Test
    fun quietSignalsSumLinearlyWithoutDistortion() {
        val a = shortArrayOf(4000, -4000, 8000, -8000)
        val b = shortArrayOf(2000, -2000, 4000, -4000)
        val out = WavMixer.mixPcm16(a, b)
        assertEquals(4, out.size)
        // Below the 0.75 knee, sum is exact within +/- 1 LSB.
        assertTrue(abs(out[0] - 6000) <= 1)
        assertTrue(abs(out[1] - (-6000)) <= 1)
        assertTrue(abs(out[2] - 12000) <= 1)
        assertTrue(abs(out[3] - (-12000)) <= 1)
    }

    @Test
    fun fullScaleSignalsSoftLimitWithoutWraparound() {
        val a = shortArrayOf(32767, -32768)
        val b = shortArrayOf(32767, -32768)
        val out = WavMixer.mixPcm16(a, b)
        assertTrue("positive peak stayed positive and bounded", out[0] in 26000..32767)
        assertTrue("negative peak stayed negative and bounded", out[1] in -32768..-26000)
    }

    @Test
    fun unequalLengthsPadShorterStemWithSilence() {
        val a = shortArrayOf(1000, 2000)
        val b = shortArrayOf(500, 500, 3000, -3000)
        val out = WavMixer.mixPcm16(a, b)
        assertEquals(4, out.size)
        assertTrue(abs(out[0] - 1500) <= 1)
        assertTrue(abs(out[2] - 3000) <= 1)
        assertTrue(abs(out[3] - (-3000)) <= 1)
    }

    @Test
    fun conformToStereoResamplesAndUpmixesMono48kToStereo44k1() {
        val mono48k = ShortArray(480) { 10000 } // 10 ms at 48 kHz mono
        val stereo44k1 = WavMixer.conformToStereo(mono48k, sampleRate = 48_000, channels = 1, targetRate = 44_100)
        assertEquals(441 * 2, stereo44k1.size)
        assertEquals(10000.toShort(), stereo44k1[0])
        assertEquals(10000.toShort(), stereo44k1[1])
    }
}
