package com.markwhite.harbor.engine

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Process
import com.markwhite.harbor.data.Recordings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.BufferedOutputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

data class HardwareCaptureState(
    val recording: Boolean = false,
    val elapsedMs: Long = 0L,
    val peak: Float = 0f,
    val inputLabel: String = "Default input",
    val error: String? = null,
)

/**
 * Records a physical FM-1 over a USB audio interface or line-in straight into Harbor's
 * `Music/Harbor` Recordings library as 16-bit PCM WAV.
 *
 * Uses a high-priority audio capture thread feeding a separate buffered disk-writer thread via a
 * bounded queue so Android FUSE/MediaStore write stalls never cause AudioRecord buffer overruns
 * (crackling), and matches the USB input device's native sample rate and channel count.
 */
class HardwareRecorder(private val context: Context, private val recordings: Recordings) {
    private val _state = MutableStateFlow(HardwareCaptureState())
    val state: StateFlow<HardwareCaptureState> = _state

    private val running = AtomicBoolean(false)
    private var captureThread: Thread? = null
    private var writerThread: Thread? = null
    @Volatile private var lastSavedUri: Uri? = null

    /** Prefer USB audio interface / line-in over the built-in microphone when connected. */
    fun preferredInputDevice(): AudioDeviceInfo? {
        val am = context.getSystemService(AudioManager::class.java) ?: return null
        val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val priority = intArrayOf(
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_AUX_LINE,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
        )
        for (type in priority) {
            inputs.firstOrNull { it.type == type }?.let { return it }
        }
        return null
    }

    /** Pick the cleanest native sample rate and channel count advertised by [device]. */
    private fun pickFormat(device: AudioDeviceInfo?): Pair<Int, Int> {
        val rates = device?.sampleRates ?: IntArray(0)
        val sampleRate = when {
            rates.isEmpty() -> 48_000
            48_000 in rates -> 48_000
            44_100 in rates -> 44_100
            else -> rates.maxOrNull()?.coerceIn(16_000, 96_000) ?: 48_000
        }
        val chs = device?.channelCounts ?: IntArray(0)
        val channels = when {
            chs.isEmpty() -> 2
            2 in chs -> 2
            1 in chs -> 1
            else -> 2
        }
        return sampleRate to channels
    }

    @SuppressLint("MissingPermission")
    private fun openAudioRecord(sampleRate: Int, channels: Int, preferred: AudioDeviceInfo?): Triple<AudioRecord, Int, Int>? {
        val candidates = listOf(
            sampleRate to channels,
            48_000 to 2,
            48_000 to 1,
            44_100 to 2,
            44_100 to 1,
        ).distinct()
        val sources = intArrayOf(MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.MIC)
        for ((sr, ch) in candidates) {
            val mask = if (ch == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
            val minBuf = AudioRecord.getMinBufferSize(sr, mask, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) continue
            // 250 ms internal AudioRecord ring cushion to absorb scheduling jitter.
            val bufSize = maxOf(minBuf * 8, sr * ch * 2 / 4)
            for (src in sources) {
                val rec = runCatching {
                    AudioRecord.Builder()
                        .setAudioSource(src)
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sr)
                                .setChannelMask(mask)
                                .build(),
                        )
                        .setBufferSizeInBytes(bufSize)
                        .build()
                }.getOrNull() ?: continue
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    if (preferred != null) rec.preferredDevice = preferred
                    return Triple(rec, sr, ch)
                }
                rec.release()
            }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    fun start(label: String = "FM-1 Hardware", customName: String? = null): Boolean {
        if (running.getAndSet(true)) return false
        lastSavedUri = null
        val preferred = preferredInputDevice()
        val (wantRate, wantCh) = pickFormat(preferred)
        val opened = openAudioRecord(wantRate, wantCh, preferred)
        if (opened == null) {
            running.set(false)
            _state.value = HardwareCaptureState(error = "Could not open audio input.")
            return false
        }
        val (recorder, sampleRate, channels) = opened
        val baseInputName = preferred?.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Audio input"
        val chTag = if (channels == 1) "mono" else "stereo"
        val inputName = "$baseInputName (${sampleRate / 1000}k $chTag)"

        val name = customName ?: recordings.nameFor(label)
        val (uri, pfd) = try {
            recordings.create(name, label, ext = "wav", mime = "audio/x-wav")
        } catch (e: Exception) {
            recorder.release()
            running.set(false)
            _state.value = HardwareCaptureState(error = e.message ?: "Could not create WAV file.")
            return false
        }

        val queue = ArrayBlockingQueue<ByteArray>(256)
        val captureDone = AtomicBoolean(false)
        _state.value = HardwareCaptureState(recording = true, inputLabel = inputName)

        // Separate disk writer thread: FUSE/MediaStore stalls never touch AudioRecord.read().
        writerThread = Thread({
            var dataBytes = 0L
            try {
                BufferedOutputStream(FileOutputStream(pfd.fileDescriptor), 65_536).use { out ->
                    out.write(wavHeader(sampleRate, channels, 16, 0L))
                    while (!captureDone.get() || queue.isNotEmpty()) {
                        val chunk = queue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                        out.write(chunk)
                        dataBytes += chunk.size
                    }
                    out.flush()
                }
                context.contentResolver.openFileDescriptor(uri, "rw")?.use { patchFd ->
                    val ch = FileOutputStream(patchFd.fileDescriptor).channel
                    ch.position(0)
                    ch.write(ByteBuffer.wrap(wavHeader(sampleRate, channels, 16, dataBytes)))
                }
                if (dataBytes > 0L) {
                    recordings.publish(uri)
                    recordings.notifyChanged()
                    lastSavedUri = uri
                } else {
                    recordings.delete(uri)
                    lastSavedUri = null
                }
            } catch (e: Exception) {
                recordings.delete(uri)
                lastSavedUri = null
                _state.value = HardwareCaptureState(error = e.message ?: "Hardware capture write failed.")
                return@Thread
            } finally {
                runCatching { pfd.close() }
                running.set(false)
            }
            _state.value = HardwareCaptureState(recording = false, inputLabel = inputName)
        }, "HarborHwWriter").apply { start() }

        // Real-time priority audio capture thread: reads continuously without disk I/O.
        captureThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val startedMs = System.currentTimeMillis()
            val chunkBytes = (sampleRate / 50) * channels * 2 // ~20 ms per read
            val scratch = ByteArray(chunkBytes.coerceAtLeast(2048))
            var lastUiMs = 0L
            try {
                recorder.startRecording()
                while (running.get()) {
                    val read = recorder.read(scratch, 0, scratch.size, AudioRecord.READ_BLOCKING)
                    if (read > 0) {
                        queue.offer(scratch.copyOf(read))
                        val now = System.currentTimeMillis()
                        if (now - lastUiMs >= 80L) {
                            lastUiMs = now
                            var peak = 0
                            var i = 0
                            while (i + 1 < read) {
                                val s = ((scratch[i + 1].toInt() shl 8) or (scratch[i].toInt() and 0xFF)).toShort().toInt()
                                val a = abs(s)
                                if (a > peak) peak = a
                                i += 2
                            }
                            _state.value = HardwareCaptureState(
                                recording = true,
                                elapsedMs = now - startedMs,
                                peak = (peak / 32768f).coerceIn(0f, 1f),
                                inputLabel = inputName,
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                _state.value = HardwareCaptureState(error = e.message ?: "Hardware capture failed.")
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                captureDone.set(true)
            }
        }, "HarborHwCapture").apply { start() }
        return true
    }

    fun stop(): Uri? {
        running.set(false)
        captureThread?.join(2000)
        writerThread?.join(3000)
        captureThread = null
        writerThread = null
        return lastSavedUri
    }

    companion object {
        fun wavHeader(sampleRate: Int, channels: Int, bitsPerSample: Int, dataBytes: Long): ByteArray {
            val byteRate = sampleRate * channels * (bitsPerSample / 8)
            val blockAlign = channels * (bitsPerSample / 8)
            val riffSize = (36L + dataBytes).coerceAtMost(0xFFFFFFFFL).toInt()
            val dataSize = dataBytes.coerceAtMost(0xFFFFFFFFL).toInt()
            return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(riffSize)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(1) // PCM
                putShort(channels.toShort())
                putInt(sampleRate)
                putInt(byteRate)
                putShort(blockAlign.toShort())
                putShort(bitsPerSample.toShort())
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataSize)
            }.array()
        }
    }
}
