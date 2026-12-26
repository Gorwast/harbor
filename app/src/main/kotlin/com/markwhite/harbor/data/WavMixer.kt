package com.markwhite.harbor.data

import android.content.Context
import android.net.Uri
import com.markwhite.harbor.engine.HardwareRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.tanh

/**
 * Offline stereo stem mixer for Studio Session recordings (Emulated Harbor + Physical FM-1).
 * Automatically conforms stems of different sample rates or channel counts (e.g. 48 kHz mono USB
 * audio + 44.1 kHz stereo Harbor) to 44.1 kHz stereo, then sums with unity gain below 0.75 full
 * scale and gentle soft-limiting above so combining two full-scale synths never hard-clips.
 */
object WavMixer {
    private const val KNEE = 0.75f
    private const val HEADROOM = 1f - KNEE
    private const val TARGET_RATE = 44_100

    /** Soft-limit a normalized sample in (-inf, +inf) into [-1f, 1f]. */
    internal fun softLimit(x: Float): Float {
        val ax = abs(x)
        if (ax <= KNEE) return x
        val excess = (ax - KNEE) / HEADROOM
        val shaped = KNEE + HEADROOM * tanh(excess.toDouble()).toFloat()
        return if (x >= 0f) shaped else -shaped
    }

    /** Sum two 16-bit interleaved PCM arrays of equal or different lengths with soft-limiting. */
    internal fun mixPcm16(a: ShortArray, b: ShortArray): ShortArray {
        val len = maxOf(a.size, b.size)
        val out = ShortArray(len)
        for (i in 0 until len) {
            val sa = if (i < a.size) a[i] / 32768f else 0f
            val sb = if (i < b.size) b[i] / 32768f else 0f
            val mixed = softLimit(sa + sb)
            out[i] = (mixed * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    /** Convert a parsed 16-bit PCM WAV (mono or stereo, any rate) to interleaved stereo at [targetRate]. */
    internal fun conformToStereo(pcm: ShortArray, sampleRate: Int, channels: Int, targetRate: Int = TARGET_RATE): ShortArray {
        if (pcm.isEmpty() || sampleRate <= 0 || channels !in 1..2) return ShortArray(0)
        if (sampleRate == targetRate && channels == 2) return pcm
        val inFrames = pcm.size / channels
        if (inFrames <= 0) return ShortArray(0)
        val ratio = sampleRate.toDouble() / targetRate.toDouble()
        val outFrames = (inFrames / ratio).roundToInt().coerceAtLeast(1)
        val out = ShortArray(outFrames * 2)
        for (f in 0 until outFrames) {
            val srcPos = f * ratio
            val i0 = srcPos.toInt().coerceIn(0, inFrames - 1)
            val i1 = (i0 + 1).coerceIn(0, inFrames - 1)
            val frac = (srcPos - i0).toFloat()
            if (channels == 1) {
                val v = pcm[i0] + (pcm[i1] - pcm[i0]) * frac
                val s = v.roundToInt().coerceIn(-32768, 32767).toShort()
                out[f * 2] = s
                out[f * 2 + 1] = s
            } else {
                val l = pcm[i0 * 2] + (pcm[i1 * 2] - pcm[i0 * 2]) * frac
                val r = pcm[i0 * 2 + 1] + (pcm[i1 * 2 + 1] - pcm[i0 * 2 + 1]) * frac
                out[f * 2] = l.roundToInt().coerceIn(-32768, 32767).toShort()
                out[f * 2 + 1] = r.roundToInt().coerceIn(-32768, 32767).toShort()
            }
        }
        return out
    }

    /** Combine two 16-bit PCM WAV stems into a published 44.1 kHz stereo Mix WAV in `Music/Harbor`. */
    suspend fun mixStems(
        context: Context,
        recordings: Recordings,
        harborUri: Uri,
        hardwareUri: Uri,
        outName: String,
        artist: String,
    ): Result<Uri> = withContext(Dispatchers.IO) {
        runCatching {
            val a = readWav(context, harborUri) ?: error("Couldn't read Harbor stem")
            val b = readWav(context, hardwareUri) ?: error("Couldn't read FM-1 stem")
            val stereoA = conformToStereo(a.pcm, a.sampleRate, a.channels, TARGET_RATE)
            val stereoB = conformToStereo(b.pcm, b.sampleRate, b.channels, TARGET_RATE)
            val mixed = mixPcm16(stereoA, stereoB)
            val bytes = ByteArray(mixed.size * 2)
            for (i in mixed.indices) {
                val s = mixed[i].toInt()
                bytes[i * 2] = (s and 0xFF).toByte()
                bytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
            }
            val (uri, pfd) = recordings.create(outName, artist, ext = "wav", mime = "audio/x-wav")
            try {
                FileOutputStream(pfd.fileDescriptor).use { out ->
                    out.write(HardwareRecorder.wavHeader(TARGET_RATE, 2, 16, bytes.size.toLong()))
                    out.write(bytes)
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

    private data class ParsedStem(val sampleRate: Int, val channels: Int, val pcm: ShortArray)

    private fun readWav(context: Context, uri: Uri): ParsedStem? {
        val raw = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        if (raw.size < 44) return null
        val channels = ((raw[23].toInt() and 0xFF) shl 8) or (raw[22].toInt() and 0xFF)
        val sampleRate = readLe32(raw, 24)
        var pos = 12
        var dataStart = 44
        var dataLen = (raw.size - 44).coerceAtLeast(0)
        while (pos + 8 <= raw.size) {
            val id = String(raw, pos, 4, Charsets.US_ASCII)
            val size = readLe32(raw, pos + 4).toLong() and 0xFFFF_FFFFL
            if (id == "data") {
                dataStart = pos + 8
                dataLen = size.coerceIn(0L, (raw.size - dataStart).coerceAtLeast(0).toLong()).toInt()
                break
            }
            val next = pos.toLong() + 8L + size + (size and 1L)
            if (next <= pos || next > raw.size) break
            pos = next.toInt()
        }
        val count = dataLen / 2
        val out = ShortArray(count)
        for (i in 0 until count) {
            val off = dataStart + i * 2
            out[i] = ((raw[off + 1].toInt() shl 8) or (raw[off].toInt() and 0xFF)).toShort()
        }
        return ParsedStem(sampleRate.coerceAtLeast(8_000), channels.coerceIn(1, 2), out)
    }

    private fun readLe32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)
}
