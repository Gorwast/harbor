package com.markwhite.harbor

import com.markwhite.harbor.engine.UsbZeroGapRepairer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class HardwareRecorderRepairTest {
    private fun shortsToLeBytes(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = samples[i].toInt()
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun leBytesToShorts(bytes: ByteArray): ShortArray {
        val out = ShortArray(bytes.size / 2)
        for (i in out.indices) {
            out[i] = ((bytes[i * 2 + 1].toInt() shl 8) or (bytes[i * 2].toInt() and 0xFF)).toShort()
        }
        return out
    }

    @Test
    fun splicesOutInsertedUsbZeroPadGapsAndRestoresExactWaveform() {
        val channels = 2
        val pureFrames = 1000
        val pure = ShortArray(pureFrames * channels)
        for (f in 0 until pureFrames) {
            val v = (sin(2.0 * PI * 440.0 * f / 48_000.0) * 12_000.0).toInt().toShort()
            pure[f * 2] = v
            pure[f * 2 + 1] = v
        }
        // Simulate FM-1 USB zero-padding: insert 8 zero frames every 240 pure frames,
        // resuming at the exact next sample N+1 (matching real FM-1 USB audio captures).
        val withGaps = ArrayList<Short>((pureFrames + 32) * channels)
        var injected = 0
        for (f in 0 until pureFrames) {
            if (f > 0 && f % 240 == 0) {
                repeat(8) { withGaps.add(0); withGaps.add(0) }
                injected++
            }
            withGaps.add(pure[f * 2])
            withGaps.add(pure[f * 2 + 1])
        }
        val raw = shortsToLeBytes(withGaps.toShortArray())
        val repairer = UsbZeroGapRepairer(channels)
        // Cut right across the first gap to verify cross-chunk splicing.
        val out1 = repairer.process(raw.copyOfRange(0, 976))
        val out2 = repairer.process(raw.copyOfRange(976, raw.size))
        val out3 = repairer.finish()
        val repaired = leBytesToShorts(out1 + out2 + out3)

        assertEquals("repaired all $injected gaps", injected, repairer.repairedGaps)
        assertEquals("spliced ${injected * 8} zero frames", injected * 8, repairer.repairedFrames)
        assertEquals("restored exact pure sample count", pure.size, repaired.size)
        for (i in pure.indices) {
            assertEquals("bit-exact sample $i", pure[i], repaired[i])
        }
        val effRate = repairer.effectiveSampleRate(48_000)
        assertTrue("effective rate reflects spliced frames ($effRate)", effRate in 46_000..47_000)
    }

    @Test
    fun leavesLongSilenceUntouched() {
        val channels = 2
        val pcm = ShortArray(400 * channels) // 400 frames of silence
        val raw = shortsToLeBytes(pcm)
        val repairer = UsbZeroGapRepairer(channels)
        val out = leBytesToShorts(repairer.process(raw) + repairer.finish())
        assertEquals(pcm.size, out.size)
        assertEquals(0, repairer.repairedGaps)
        assertEquals(48_000, repairer.effectiveSampleRate(48_000))
        assertTrue(out.all { it == 0.toShort() })
    }

    @Test
    fun buildsMultichannelCandidatesForH1TenChannel44k() {
        val cands = com.markwhite.harbor.engine.HardwareRecorder.buildCaptureCandidates(
            deviceRates = intArrayOf(44_100),
            deviceChannels = intArrayOf(10),
        )
        assertTrue(cands.isNotEmpty())
        // First candidate cherry-picks ch 1 & 2 via index mask 0x03 (stays under Android's 8-ch ceiling)
        assertEquals(44_100, cands[0].sampleRate)
        assertEquals(2, cands[0].captureChannels)
        assertEquals(0x03, cands[0].channelIndexMask)
        assertEquals(2, cands[0].outputChannels)
        // Second candidate requests full 10-channel index mask 0x3FF
        assertEquals(10, cands[1].captureChannels)
        assertEquals(0x3FF, cands[1].channelIndexMask)
    }

    @Test
    fun extractsStereoMasterFromTenChannelInterleavedPcm() {
        val frames = 16
        val ch = 10
        val multi = ShortArray(frames * ch)
        for (f in 0 until frames) {
            multi[f * ch + 0] = (1000 + f).toShort()  // ch 1 (L master)
            multi[f * ch + 1] = (-2000 - f).toShort() // ch 2 (R master)
            for (c in 2 until ch) {
                multi[f * ch + c] = (9999).toShort()  // ch 3..10 stems
            }
        }
        val raw = shortsToLeBytes(multi)
        val extracted = leBytesToShorts(com.markwhite.harbor.engine.HardwareRecorder.extractStereoMaster(raw, ch))
        assertEquals(frames * 2, extracted.size)
        for (f in 0 until frames) {
            assertEquals((1000 + f).toShort(), extracted[f * 2])
            assertEquals((-2000 - f).toShort(), extracted[f * 2 + 1])
        }
    }

    @Test
    fun parsesUac1TenChannel44kDescriptorLikeH1() {
        // Synthetic USB descriptor: Device(18) + Config(9) + AS Alt0(9) + AS Alt1(9) + FormatTypeI(11) + IsoInEp(9) + EpGen(7)
        val raw = byteArrayOf(
            // Device descriptor (18 bytes)
            18, 1, 0, 2, 0, 0, 0, 64, 0x34, 0x12, 0x78, 0x56, 0, 1, 1, 2, 0, 1,
            // Config descriptor (9 bytes)
            9, 2, 54, 0, 2, 1, 0, 0x80.toByte(), 50,
            // AudioStreaming Interface 1 Alt 0 (zero bandwidth, 9 bytes)
            9, 4, 1, 0, 0, 1, 2, 0, 0,
            // AudioStreaming Interface 1 Alt 1 (active, 1 endpoint, 9 bytes)
            9, 4, 1, 1, 1, 1, 2, 0, 0,
            // CS_INTERFACE FORMAT_TYPE_I: 10 channels, 2 bytes/sample, 16-bit, 1 discrete rate = 44100 (0x00AC44)
            11, 0x24, 2, 1, 10, 2, 16, 1, 0x44, 0xAC.toByte(), 0x00,
            // Isochronous IN Endpoint 0x82, maxPacketSize = 900 (0x0384)
            9, 5, 0x82.toByte(), 0x05, 0x84.toByte(), 0x03, 1, 0, 0,
            // CS_ENDPOINT EP_GENERAL: sampling freq control supported (bit 0 = 1)
            7, 0x25, 1, 1, 0, 0, 0,
        )
        val info = com.markwhite.harbor.engine.UsbAudioDiscovery.parseUac1CaptureStream(raw)
        assertTrue(info != null)
        info!!
        assertEquals(1, info.interfaceNumber)
        assertEquals(1, info.altSetting)
        assertEquals(0x82, info.endpointAddress)
        assertEquals(900, info.maxPacketSize)
        assertEquals(10, info.channels)
        assertEquals(2, info.sampleBytes)
        assertEquals(listOf(44_100), info.rates)
        assertEquals(44_100, info.preferredRate())
        assertTrue(info.rateControl)
    }
}
