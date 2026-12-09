package com.markwhite.harbor.data

import android.content.Context
import android.net.Uri
import com.markwhite.harbor.engine.HardwareRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

/** Options for preparing a WAV recording for FM-1 sampler/wavetable firmwares. */
data class SamplePrepOptions(
    /** Normalized trim range in 0f..1f. */
    val startFrac: Float = 0f,
    val endFrac: Float = 1f,
    /** Peak-normalize to -0.5 dB (~0.944 full scale). */
    val normalize: Boolean = true,
    /** Target sample rate in Hz (e.g. 44100, 22050, 16000). */
    val targetSampleRate: Int = 22_050,
    /** True to downmix stereo to mono for sampler/wavetable slots. */
    val mono: Boolean = true,
)

/**
 * Trims, peak-normalizes, downmixes, and linearly resamples a 16/24-bit WAV recording into a new
 * 16-bit PCM WAV saved in `Music/Harbor`.
 */
object SamplePrep {
    suspend fun process(
        context: Context,
        recordings: Recordings,
        item: RecordingItem,
        options: SamplePrepOptions,
    ): Result<Uri> = withContext(Dispatchers.IO) {
        runCatching {
            val raw = context.contentResolver.openInputStream(item.uri)?.use { it.readBytes() }
                ?: error("Could not read recording")
            val parsed = parseWavPcm(raw) ?: error("Only 16-bit or 24-bit PCM WAV files can be prepped.")

            val startFrac = options.startFrac.coerceIn(0f, 0.98f)
            val endFrac = options.endFrac.coerceIn(startFrac + 0.01f, 1f)
            val totalFrames = parsed.samples.size / parsed.channels
            val firstFrame = (totalFrames * startFrac).toInt().coerceIn(0, (totalFrames - 1).coerceAtLeast(0))
            val lastFrame = (totalFrames * endFrac).toInt().coerceIn(firstFrame + 1, totalFrames)
            val trimmedFrames = lastFrame - firstFrame

            // 1. Trim and optionally downmix to mono.
            val outChannels = if (options.mono) 1 else parsed.channels
            val trimmed = FloatArray(trimmedFrames * outChannels)
            for (f in 0 until trimmedFrames) {
                val srcBase = (firstFrame + f) * parsed.channels
                if (options.mono && parsed.channels > 1) {
                    var sum = 0f
                    for (c in 0 until parsed.channels) sum += parsed.samples[srcBase + c]
                    trimmed[f] = sum / parsed.channels
                } else {
                    for (c in 0 until outChannels) {
                        trimmed[f * outChannels + c] = parsed.samples[srcBase + c.coerceAtMost(parsed.channels - 1)]
                    }
                }
            }

            // 2. Linear resample to targetSampleRate.
            val resampled = if (options.targetSampleRate == parsed.sampleRate) {
                trimmed
            } else {
                val ratio = parsed.sampleRate.toDouble() / options.targetSampleRate.toDouble()
                val outFrames = (trimmedFrames / ratio).roundToInt().coerceAtLeast(1)
                val dst = FloatArray(outFrames * outChannels)
                for (f in 0 until outFrames) {
                    val srcPos = f * ratio
                    val i0 = srcPos.toInt().coerceIn(0, trimmedFrames - 1)
                    val i1 = (i0 + 1).coerceIn(0, trimmedFrames - 1)
                    val frac = (srcPos - i0).toFloat()
                    for (c in 0 until outChannels) {
                        val s0 = trimmed[i0 * outChannels + c]
                        val s1 = trimmed[i1 * outChannels + c]
                        dst[f * outChannels + c] = s0 + (s1 - s0) * frac
                    }
                }
                dst
            }

            // 3. Peak normalize to -0.5 dB (~0.944).
            if (options.normalize) {
                var peak = 0f
                for (v in resampled) {
                    val a = abs(v)
                    if (a > peak) peak = a
                }
                if (peak > 0.0005f) {
                    val gain = 0.944f / peak
                    for (i in resampled.indices) {
                        resampled[i] = (resampled[i] * gain).coerceIn(-1f, 1f)
                    }
                }
            }

            // 4. Encode 16-bit PCM WAV into Music/Harbor.
            val pcm = ByteArray(resampled.size * 2)
            for (i in resampled.indices) {
                val s = (resampled[i].coerceIn(-1f, 1f) * 32767f).roundToInt().coerceIn(-32768, 32767)
                pcm[i * 2] = (s and 0xFF).toByte()
                pcm[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
            }
            val rateTag = "${options.targetSampleRate / 1000}k"
            val chTag = if (outChannels == 1) "mono" else "stereo"
            val outName = "${item.title} ($rateTag $chTag)"
            val (uri, pfd) = recordings.create(outName, item.firmware, ext = "wav", mime = "audio/x-wav")
            try {
                FileOutputStream(pfd.fileDescriptor).use { out ->
                    out.write(HardwareRecorder.wavHeader(options.targetSampleRate, outChannels, 16, pcm.size.toLong()))
                    out.write(pcm)
                    out.flush()
                }
                recordings.publish(uri)
                recordings.notifyChanged()
            } catch (e: Exception) {
                recordings.delete(uri)
                throw e
            } finally {
                runCatching { pfd.close() }
            }
            uri
        }
    }

    private data class ParsedWav(val sampleRate: Int, val channels: Int, val samples: FloatArray)

    private fun parseWavPcm(bytes: ByteArray): ParsedWav? {
        if (bytes.size < 44) return null
        val channels = ((bytes[23].toInt() and 0xFF) shl 8) or (bytes[22].toInt() and 0xFF)
        val sampleRate = readLe32(bytes, 24)
        val bitsPerSample = ((bytes[35].toInt() and 0xFF) shl 8) or (bytes[34].toInt() and 0xFF)
        if (channels !in 1..2 || sampleRate <= 0 || (bitsPerSample != 16 && bitsPerSample != 24)) return null
        var pos = 12
        var dataStart = 44
        var dataLen = (bytes.size - 44).coerceAtLeast(0)
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = readLe32(bytes, pos + 4)
            if (id == "data") {
                dataStart = pos + 8
                dataLen = size.coerceIn(0, (bytes.size - dataStart).coerceAtLeast(0))
                break
            }
            pos += 8 + size + (size and 1)
        }
        val bps = bitsPerSample / 8
        val count = dataLen / bps
        if (count <= 0) return null
        val samples = FloatArray(count)
        for (i in 0 until count) {
            val off = dataStart + i * bps
            samples[i] = if (bps == 2) {
                val s = ((bytes[off + 1].toInt() shl 8) or (bytes[off].toInt() and 0xFF)).toShort().toInt()
                s / 32768f
            } else {
                val raw = (bytes[off + 2].toInt() shl 16) or ((bytes[off + 1].toInt() and 0xFF) shl 8) or (bytes[off].toInt() and 0xFF)
                raw / 8388608f
            }
        }
        return ParsedWav(sampleRate, channels, samples)
    }

    private fun readLe32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)
}
