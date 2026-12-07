package com.markwhite.harbor.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import kotlin.math.abs

/**
 * Computes a downsampled amplitude envelope (0f..1f per bucket) for a recording so the inline
 * player can draw a visual scrubbing waveform behind its seek bar.
 */
object Waveform {
    private const val DEFAULT_BUCKETS = 72

    suspend fun extract(context: Context, uri: Uri, ext: String, buckets: Int = DEFAULT_BUCKETS): FloatArray? =
        withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    when (ext.lowercase()) {
                        "wav" -> extractWav(stream, buckets)
                        "aiff", "aif" -> extractAiff(stream, buckets)
                        else -> extractFallbackBytes(stream, buckets)
                    }
                }
            }.getOrNull()
        }

    internal fun extractWav(stream: InputStream, buckets: Int = DEFAULT_BUCKETS): FloatArray? {
        val bytes = stream.readBytes()
        if (bytes.size < 44) return null
        val bitsPerSample = ((bytes[35].toInt() and 0xFF) shl 8) or (bytes[34].toInt() and 0xFF)
        val bytesPerSample = when (bitsPerSample) {
            16 -> 2
            24 -> 3
            else -> 2
        }
        // Locate the "data" chunk.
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
        val totalSamples = dataLen / bytesPerSample
        if (totalSamples <= 0) return null
        val out = FloatArray(buckets)
        val samplesPerBucket = (totalSamples.toFloat() / buckets).coerceAtLeast(1f)
        for (b in 0 until buckets) {
            val startSample = (b * samplesPerBucket).toInt()
            val endSample = ((b + 1) * samplesPerBucket).toInt().coerceAtMost(totalSamples)
            // Stride within large buckets so long recordings stay instant.
            val step = ((endSample - startSample) / 256).coerceAtLeast(1)
            var peak = 0f
            var s = startSample
            while (s < endSample) {
                val off = dataStart + s * bytesPerSample
                if (off + bytesPerSample > bytes.size) break
                val v = if (bytesPerSample == 2) {
                    val sample = ((bytes[off + 1].toInt() shl 8) or (bytes[off].toInt() and 0xFF)).toShort().toInt()
                    abs(sample) / 32768f
                } else {
                    val raw = (bytes[off + 2].toInt() shl 16) or ((bytes[off + 1].toInt() and 0xFF) shl 8) or (bytes[off].toInt() and 0xFF)
                    abs(raw) / 8388608f
                }
                if (v > peak) peak = v
                s += step
            }
            out[b] = peak
        }
        return normalize(out)
    }

    internal fun extractAiff(stream: InputStream, buckets: Int = DEFAULT_BUCKETS): FloatArray? {
        val bytes = stream.readBytes()
        if (bytes.size < 54) return null
        var pos = 12
        var dataStart = 54
        var dataLen = (bytes.size - 54).coerceAtLeast(0)
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = readBe32(bytes, pos + 4)
            if (id == "SSND") {
                dataStart = pos + 16 // 8-byte header + 4-byte offset + 4-byte blockSize
                dataLen = (size - 8).coerceIn(0, (bytes.size - dataStart).coerceAtLeast(0))
                break
            }
            pos += 8 + size + (size and 1)
        }
        val totalSamples = dataLen / 2
        if (totalSamples <= 0) return null
        val out = FloatArray(buckets)
        val samplesPerBucket = (totalSamples.toFloat() / buckets).coerceAtLeast(1f)
        for (b in 0 until buckets) {
            val startSample = (b * samplesPerBucket).toInt()
            val endSample = ((b + 1) * samplesPerBucket).toInt().coerceAtMost(totalSamples)
            val step = ((endSample - startSample) / 256).coerceAtLeast(1)
            var peak = 0f
            var s = startSample
            while (s < endSample) {
                val off = dataStart + s * 2
                if (off + 2 > bytes.size) break
                val sample = ((bytes[off].toInt() shl 8) or (bytes[off + 1].toInt() and 0xFF)).toShort().toInt()
                val v = abs(sample) / 32768f
                if (v > peak) peak = v
                s += step
            }
            out[b] = peak
        }
        return normalize(out)
    }

    /** Lightweight visual envelope fallback for compressed formats (e.g. M4A). */
    private fun extractFallbackBytes(stream: InputStream, buckets: Int): FloatArray? {
        val bytes = stream.readBytes()
        if (bytes.size < buckets) return null
        val out = FloatArray(buckets)
        val chunk = (bytes.size / buckets).coerceAtLeast(1)
        for (b in 0 until buckets) {
            val start = b * chunk
            val end = (start + chunk).coerceAtMost(bytes.size)
            var sum = 0
            val step = ((end - start) / 128).coerceAtLeast(1)
            var count = 0
            var i = start
            while (i < end) {
                sum += abs(bytes[i].toInt())
                count++
                i += step
            }
            out[b] = if (count > 0) (sum.toFloat() / count) / 128f else 0.1f
        }
        return normalize(out)
    }

    private fun normalize(peaks: FloatArray): FloatArray {
        val max = peaks.maxOrNull()?.takeIf { it > 0.001f } ?: return FloatArray(peaks.size) { 0.1f }
        for (i in peaks.indices) {
            peaks[i] = (peaks[i] / max).coerceIn(0.06f, 1f)
        }
        return peaks
    }

    private fun readLe32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun readBe32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or
            ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or
            (b[o + 3].toInt() and 0xFF)
}
