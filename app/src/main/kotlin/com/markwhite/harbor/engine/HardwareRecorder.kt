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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

data class HardwareCaptureState(
    val recording: Boolean = false,
    val elapsedMs: Long = 0L,
    val peak: Float = 0f,
    val inputLabel: String = "Default input",
    val diagnostics: String = "",
    val gapsRepaired: Int = 0,
    val error: String? = null,
)

/** One AudioRecord configuration candidate (`channelIndexMask == 0` uses positional MONO/STEREO). */
internal data class CaptureCandidate(
    val sampleRate: Int,
    val captureChannels: Int,
    val channelIndexMask: Int = 0,
) {
    val outputChannels: Int get() = if (captureChannels == 1) 1 else 2
}

/**
 * Records a physical FM-1 over a USB audio interface or line-in straight into Harbor's
 * `Music/Harbor` Recordings library as 16-bit PCM WAV.
 *
 * Supports mono, stereo, and multichannel USB audio devices (such as `h1`'s 10-channel 44.1 kHz
 * interface via `AudioFormat.Builder.setChannelIndexMask`, automatically extracting hardware
 * channels 1 & 2 as the stereo master mix).
 */
class HardwareRecorder(private val context: Context, private val recordings: Recordings) {
    private val _state = MutableStateFlow(HardwareCaptureState())
    val state: StateFlow<HardwareCaptureState> = _state

    private val running = AtomicBoolean(false)
    private var captureThread: Thread? = null
    private var writerThread: Thread? = null
    private var directSession: DirectUsbSession? = null
    private var directUri: Uri? = null
    private var directInputLabel: String = ""
    private val monitoring = AtomicBoolean(false)
    @Volatile private var thruEnabled = false
    @Volatile private var thruGain = 1.0f
    @Volatile private var thruDrive = 0.0f
    @Volatile private var thruDelay = 0.0f
    @Volatile private var lastSavedUri: Uri? = null

    val isMonitoring: Boolean get() = monitoring.get()

    /** Update live FM-1 USB audio thru & real-time Stereo FX parameters (gain, tape drive, delay). */
    fun setThruParams(enabled: Boolean, gain: Float = thruGain, drive: Float = thruDrive, delayMix: Float = thruDelay) {
        thruEnabled = enabled
        thruGain = gain.coerceIn(0f, 2f)
        thruDrive = drive.coerceIn(0f, 1f)
        thruDelay = delayMix.coerceIn(0f, 0.75f)
        NativeEngine.setUsbThru(enabled, thruGain, thruDrive, thruDelay)
    }

    /**
     * Start live FM-1 USB Audio Thru monitoring without recording a file, so you hear your physical
     * FM-1 directly through Harbor's AAudio output (+ optional live Stereo FX).
     */
    fun startMonitor(): Boolean {
        if (running.get() || monitoring.getAndSet(true)) return true
        val usbDev = UsbAudioDiscovery.findCaptureDevice(context)
        if (usbDev == null) {
            monitoring.set(false)
            _state.value = _state.value.copy(error = "Connect a physical FM-1 over USB-C for live audio thru.")
            return false
        }
        setThruParams(true)
        val res = startDirectUsb(usbDev, label = "FM-1 Thru", customName = null, monitorOnly = true)
        if (res.isFailure) {
            monitoring.set(false)
            setThruParams(false)
            _state.value = _state.value.copy(error = res.exceptionOrNull()?.message ?: "Could not start FM-1 live audio thru.")
            return false
        }
        return true
    }

    /** Stop monitor-only USB audio thru stream (does not affect an active recording). */
    fun stopMonitor() {
        if (!monitoring.getAndSet(false)) return
        setThruParams(false)
        if (!running.get()) {
            captureThread?.join(1500)
            captureThread = null
            val session = directSession
            if (session != null) {
                directSession = null
                NativeEngine.usbAudioStop()
                session.close()
            }
            _state.value = _state.value.copy(peak = 0f)
        }
    }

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

    /** Human-readable snapshot of the currently detected USB / line-in audio input device. */
    fun probeInputDiagnostics(): String {
        val usbDev = UsbAudioDiscovery.findCaptureDevice(context)
        val d = preferredInputDevice()
        if (usbDev != null) {
            val uName = usbDev.productName?.takeIf { it.isNotBlank() } ?: "USB Audio"
            val extra = d?.let {
                val rates = it.sampleRates.takeIf { r -> r.isNotEmpty() }?.joinToString("/") { r -> if (r == 44_100) "44.1k" else "${r / 1000}k" } ?: "any"
                val chs = it.channelCounts.takeIf { c -> c.isNotEmpty() }?.joinToString("/") { c -> "${c}ch" } ?: "any"
                " ($rates · $chs)"
            }.orEmpty()
            return "Direct UAC1: $uName$extra"
        }
        if (d == null) return "No USB / line-in audio input detected (will use built-in mic)"
        val name = d.productName?.toString()?.ifBlank { "USB Audio" } ?: "USB Audio"
        val rates = d.sampleRates.takeIf { it.isNotEmpty() }?.joinToString("/") { if (it == 44_100) "44.1k" else "${it / 1000}k" } ?: "any"
        val chs = d.channelCounts.takeIf { it.isNotEmpty() }?.joinToString("/") { "${it}ch" } ?: "any"
        val masks = d.channelIndexMasks.takeIf { it.isNotEmpty() }?.joinToString(",") { "0x${it.toString(16)}" }
        return buildString {
            append("$name · rates: $rates · ch: $chs")
            if (masks != null) append(" · masks: $masks")
        }
    }

    @SuppressLint("MissingPermission")
    private fun openAudioRecord(preferred: AudioDeviceInfo?): Pair<AudioRecord, OpenedCapture>? {
        val candidates = buildCaptureCandidates(
            deviceRates = preferred?.sampleRates ?: IntArray(0),
            deviceChannels = preferred?.channelCounts ?: IntArray(0),
            deviceIndexMasks = preferred?.channelIndexMasks ?: IntArray(0),
        )
        val sources = intArrayOf(MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.MIC)
        for (c in candidates) {
            val bufSize = if (c.channelIndexMask != 0) {
                // getMinBufferSize does not accept channel index masks; 250 ms ring >= 32 KB is safe.
                maxOf(c.sampleRate * c.captureChannels * 2 / 4, 32_768)
            } else {
                val mask = if (c.captureChannels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
                val minBuf = AudioRecord.getMinBufferSize(c.sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
                if (minBuf <= 0) continue
                maxOf(minBuf * 8, c.sampleRate * c.captureChannels * 2 / 4)
            }
            for (src in sources) {
                val rec = runCatching {
                    val fmtBuilder = AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(c.sampleRate)
                    if (c.channelIndexMask != 0) {
                        fmtBuilder.setChannelIndexMask(c.channelIndexMask)
                    } else {
                        fmtBuilder.setChannelMask(
                            if (c.captureChannels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO,
                        )
                    }
                    AudioRecord.Builder()
                        .setAudioSource(src)
                        .setAudioFormat(fmtBuilder.build())
                        .setBufferSizeInBytes(bufSize)
                        .build()
                }.getOrNull() ?: continue
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    if (preferred != null) rec.preferredDevice = preferred
                    return rec to OpenedCapture(c, src)
                }
                rec.release()
            }
        }
        return null
    }

    private data class OpenedCapture(val candidate: CaptureCandidate, val audioSource: Int)

    @SuppressLint("MissingPermission")
    fun start(
        label: String = "FM-1 Hardware",
        customName: String? = null,
        repairZeroGaps: Boolean = true,
    ): Boolean {
        if (running.getAndSet(true)) return false
        lastSavedUri = null
        val wasMonitoring = monitoring.getAndSet(false)
        if (wasMonitoring) {
            // Seamlessly release monitor-only session before opening record + live thru session.
            captureThread?.join(1500)
            captureThread = null
            directSession?.let { s ->
                directSession = null
                NativeEngine.usbAudioStop()
                s.close()
            }
        }

        // Primary path for USB Audio Class 1 devices (e.g. physical FM-1 running h1, SLOOP, Felucca):
        // direct usbdevfs isochronous capture bypasses Android's AudioFlinger (8-ch cap & 48 kHz forcing).
        val usbDev = UsbAudioDiscovery.findCaptureDevice(context)
        if (usbDev != null) {
            val directRes = startDirectUsb(usbDev, label, customName, monitorOnly = false)
            if (directRes.isSuccess) return true
            EventLog.w("hw-rec: direct UAC1 failed (${directRes.exceptionOrNull()?.message}); falling back to AudioRecord")
        }

        val preferred = preferredInputDevice()
        val opened = openAudioRecord(preferred)
        if (opened == null) {
            running.set(false)
            _state.value = HardwareCaptureState(
                diagnostics = probeInputDiagnostics(),
                error = "Could not open audio input (${probeInputDiagnostics()}).",
            )
            return false
        }
        val (recorder, info) = opened
        val cand = info.candidate
        val sampleRate = cand.sampleRate
        val captureChannels = recorder.channelCount.takeIf { it > 0 } ?: cand.captureChannels
        val outChannels = if (captureChannels == 1) 1 else 2
        val srcName = if (info.audioSource == MediaRecorder.AudioSource.UNPROCESSED) "UNPROCESSED" else "MIC"
        val baseInputName = preferred?.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Audio input"
        val chTag = when {
            captureChannels > 2 -> "${captureChannels}ch→stereo"
            captureChannels == 1 -> "mono"
            else -> "stereo"
        }
        val rateTag = if (sampleRate == 44_100) "44.1k" else "${sampleRate / 1000}k"
        val inputName = "$baseInputName ($rateTag $chTag)"
        val maskTag = if (cand.channelIndexMask != 0) " mask=0x${cand.channelIndexMask.toString(16)}" else ""
        val openDiag = "$inputName · $srcName$maskTag · repair=${if (repairZeroGaps) "on" else "off"}"
        EventLog.i(
            "hw-rec: open $openDiag, devRates=${preferred?.sampleRates?.joinToString(",") ?: "none"}, " +
                "devCh=${preferred?.channelCounts?.joinToString(",") ?: "none"}",
        )

        val name = customName ?: recordings.nameFor(label)
        val (uri, pfd) = try {
            recordings.create(name, label, ext = "wav", mime = "audio/x-wav")
        } catch (e: Exception) {
            recorder.release()
            running.set(false)
            _state.value = HardwareCaptureState(diagnostics = openDiag, error = e.message ?: "Could not create WAV file.")
            return false
        }

        val queue = ArrayBlockingQueue<ByteArray>(256)
        val captureDone = AtomicBoolean(false)
        val liveGaps = AtomicInteger(0)
        val routedLabel = java.util.concurrent.atomic.AtomicReference(openDiag)
        _state.value = HardwareCaptureState(recording = true, inputLabel = inputName, diagnostics = openDiag)

        // Separate disk writer thread: FUSE/MediaStore stalls never touch AudioRecord.read().
        writerThread = Thread({
            var dataBytes = 0L
            val repairer = if (repairZeroGaps) UsbZeroGapRepairer(outChannels) else null
            try {
                BufferedOutputStream(FileOutputStream(pfd.fileDescriptor), 65_536).use { out ->
                    out.write(wavHeader(sampleRate, outChannels, 16, 0L))
                    while (!captureDone.get() || queue.isNotEmpty()) {
                        val chunk = queue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                        val stereoOrMono = if (captureChannels > 2) extractStereoMaster(chunk, captureChannels) else chunk
                        val processed = if (repairer != null) {
                            val r = repairer.process(stereoOrMono)
                            liveGaps.set(repairer.repairedGaps)
                            r
                        } else stereoOrMono
                        if (processed.isNotEmpty()) {
                            out.write(processed)
                            dataBytes += processed.size
                        }
                    }
                    val tail = repairer?.finish() ?: ByteArray(0)
                    if (tail.isNotEmpty()) {
                        out.write(tail)
                        dataBytes += tail.size
                    }
                    out.flush()
                }
                val finalRate = repairer?.effectiveSampleRate(sampleRate) ?: sampleRate
                val gaps = repairer?.repairedGaps ?: 0
                val frames = repairer?.repairedFrames ?: 0
                val finalDiag = "${routedLabel.get()} · gaps=$gaps · rate=${finalRate}Hz"
                if (gaps > 0) {
                    EventLog.i("hw-rec: spliced $gaps USB zero-pad gaps ($frames frames), effectiveRate=$finalRate Hz")
                }
                context.contentResolver.openFileDescriptor(uri, "rw")?.use { patchFd ->
                    val ch = FileOutputStream(patchFd.fileDescriptor).channel
                    ch.position(0)
                    ch.write(ByteBuffer.wrap(wavHeader(finalRate, outChannels, 16, dataBytes)))
                }
                if (dataBytes > 0L) {
                    recordings.publish(uri)
                    recordings.notifyChanged()
                    lastSavedUri = uri
                } else {
                    recordings.delete(uri)
                    lastSavedUri = null
                }
                _state.value = HardwareCaptureState(
                    recording = false,
                    inputLabel = inputName,
                    diagnostics = finalDiag,
                    gapsRepaired = gaps,
                )
            } catch (e: Exception) {
                recordings.delete(uri)
                lastSavedUri = null
                _state.value = HardwareCaptureState(
                    inputLabel = inputName,
                    diagnostics = routedLabel.get(),
                    error = e.message ?: "Hardware capture write failed.",
                )
                return@Thread
            } finally {
                runCatching { pfd.close() }
                running.set(false)
            }
        }, "HarborHwWriter").apply { start() }

        // Real-time priority audio capture thread: reads continuously without disk I/O.
        captureThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val startedMs = System.currentTimeMillis()
            val frameBytes = captureChannels * 2
            val chunkBytes = ((sampleRate / 50) * frameBytes).coerceAtLeast(2048 * (captureChannels / 2).coerceAtLeast(1))
            val alignedChunk = (chunkBytes / frameBytes) * frameBytes
            val scratch = ByteArray(alignedChunk.coerceAtLeast(frameBytes * 64))
            var lastUiMs = 0L
            try {
                recorder.startRecording()
                val routed = recorder.routedDevice
                if (routed != null) {
                    val rName = routed.productName?.toString()?.ifBlank { "dev#${routed.id}" } ?: "dev#${routed.id}"
                    routedLabel.set("$rName ($rateTag $chTag · $srcName$maskTag)")
                    if (preferred != null && routed.id != preferred.id) {
                        EventLog.w("hw-rec: routed to $rName (type ${routed.type}) instead of ${preferred.productName}")
                    }
                }
                while (running.get()) {
                    val read = recorder.read(scratch, 0, scratch.size, AudioRecord.READ_BLOCKING)
                    if (read > 0) {
                        queue.offer(scratch.copyOf(read))
                        val now = System.currentTimeMillis()
                        if (now - lastUiMs >= 80L) {
                            lastUiMs = now
                            var peak = 0
                            var i = 0
                            // Meter hardware channels 1 & 2 (master stereo mix).
                            while (i + outChannels * 2 <= read) {
                                val s0 = ((scratch[i + 1].toInt() shl 8) or (scratch[i].toInt() and 0xFF)).toShort().toInt()
                                val a0 = abs(s0)
                                if (a0 > peak) peak = a0
                                if (outChannels >= 2) {
                                    val s1 = ((scratch[i + 3].toInt() shl 8) or (scratch[i + 2].toInt() and 0xFF)).toShort().toInt()
                                    val a1 = abs(s1)
                                    if (a1 > peak) peak = a1
                                }
                                i += frameBytes
                            }
                            val gapsNow = liveGaps.get()
                            _state.value = HardwareCaptureState(
                                recording = true,
                                elapsedMs = now - startedMs,
                                peak = (peak / 32768f).coerceIn(0f, 1f),
                                inputLabel = inputName,
                                diagnostics = "${routedLabel.get()} · gaps=$gapsNow",
                                gapsRepaired = gapsNow,
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                _state.value = HardwareCaptureState(
                    inputLabel = inputName,
                    diagnostics = routedLabel.get(),
                    error = e.message ?: "Hardware capture failed.",
                )
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                captureDone.set(true)
            }
        }, "HarborHwCapture").apply { start() }
        return true
    }

    private fun startDirectUsb(
        device: android.hardware.usb.UsbDevice,
        label: String,
        customName: String?,
        monitorOnly: Boolean = false,
    ): Result<Unit> = runCatching {
        val session = UsbAudioDiscovery.openSession(context, device).getOrThrow()
        val s = session.stream
        val rateTag = if (session.sampleRate == 44_100) "44.1k" else "${session.sampleRate / 1000}k"
        val chTag = when {
            s.channels > 2 -> "${s.channels}ch→stereo"
            s.channels == 1 -> "mono"
            else -> "stereo"
        }
        val modeTag = if (monitorOnly) "Live Thru" else "Direct USB"
        val inputName = "${session.deviceName} ($rateTag $chTag · $modeTag)"
        val baseDiag = "Direct UAC1 · ${session.deviceName} · $rateTag $chTag · ep=0x${s.endpointAddress.toString(16)} maxp=${s.maxPacketSize}"
        EventLog.i("hw-rec: $baseDiag${if (monitorOnly) " (monitor-only)" else ""}")

        var uri: Uri? = null
        val wavFd = if (monitorOnly) {
            -1
        } else {
            val name = customName ?: recordings.nameFor(label)
            val (u, pfd) = try {
                recordings.create(name, label, ext = "wav", mime = "audio/x-wav")
            } catch (e: Exception) {
                session.close()
                throw e
            }
            uri = u
            pfd.detachFd()
        }
        val started = NativeEngine.usbAudioStart(
            usbFd = session.usbFd,
            wavFd = wavFd,
            endpoint = s.endpointAddress,
            maxPacketSize = s.maxPacketSize,
            sampleRate = session.sampleRate,
            channels = s.channels,
            sampleBytes = s.sampleBytes,
        )
        if (!started) {
            session.close()
            uri?.let { recordings.delete(it) }
            error("NativeEngine.usbAudioStart returned false")
        }
        directSession = session
        directUri = uri
        directInputLabel = inputName
        _state.value = HardwareCaptureState(recording = !monitorOnly, inputLabel = inputName, diagnostics = baseDiag)

        captureThread = Thread({
            val startedMs = System.currentTimeMillis()
            val statsBuf = LongArray(6)
            while (running.get() || monitoring.get()) {
                NativeEngine.usbAudioStats(statsBuf)
                val stillRunning = statsBuf[0] != 0L
                val frames = statsBuf[1]
                val peak = (statsBuf[2] / 32768f).coerceIn(0f, 1f)
                val ok = statsBuf[3]
                val empty = statsBuf[4]
                val err = statsBuf[5]
                val elapsed = System.currentTimeMillis() - startedMs
                _state.value = HardwareCaptureState(
                    recording = !monitorOnly && stillRunning && running.get(),
                    elapsedMs = if (monitorOnly) 0L else elapsed,
                    peak = peak,
                    inputLabel = inputName,
                    diagnostics = "$baseDiag · ok=$ok empty=$empty err=$err (${frames / session.sampleRate.coerceAtLeast(1)}s)",
                )
                if (!stillRunning) {
                    // Unexpected USB detach or URB failure: clean up native handle, session, and pending file.
                    if (running.get() || monitoring.get()) {
                        running.set(false)
                        monitoring.set(false)
                        val detachedSession = directSession
                        if (detachedSession != null) {
                            directSession = null
                            val detachedUri = directUri
                            directUri = null
                            val res = NativeEngine.usbAudioStop()
                            detachedSession.close()
                            val okFrames = res?.getOrNull(0) ?: frames
                            if (detachedUri != null && okFrames > 0L) {
                                recordings.publish(detachedUri)
                                recordings.notifyChanged()
                                lastSavedUri = detachedUri
                            } else if (detachedUri != null) {
                                recordings.delete(detachedUri)
                                lastSavedUri = null
                            }
                            _state.value = HardwareCaptureState(
                                recording = false,
                                inputLabel = directInputLabel,
                                diagnostics = baseDiag,
                                error = "USB audio device disconnected.",
                            )
                        }
                    }
                    break
                }
                runCatching { Thread.sleep(80L) }
            }
        }, "HarborUac1Mon").apply { start() }
    }

    fun isDirectUsbActive(): Boolean = directSession != null

    fun stop(): Uri? {
        running.set(false)
        captureThread?.join(2000)
        captureThread = null

        val session = directSession
        if (session != null) {
            directSession = null
            val uri = directUri
            directUri = null
            val res = NativeEngine.usbAudioStop()
            session.close()
            val frames = res?.getOrNull(0) ?: 0L
            val ok = res?.getOrNull(1) ?: 0L
            val empty = res?.getOrNull(2) ?: 0L
            val err = res?.getOrNull(3) ?: 0L
            if (uri != null && frames > 0L) {
                recordings.publish(uri)
                recordings.notifyChanged()
                lastSavedUri = uri
            } else if (uri != null) {
                recordings.delete(uri)
                lastSavedUri = null
            }
            _state.value = HardwareCaptureState(
                recording = false,
                inputLabel = directInputLabel,
                diagnostics = "Direct UAC1 · ${session.deviceName} · ${frames}f ok=$ok empty=$empty err=$err",
            )
            return lastSavedUri
        }

        writerThread?.join(3000)
        writerThread = null
        return lastSavedUri
    }

    companion object {
        /**
         * Build ordered AudioRecord format candidates for a USB/line-in device.
         *
         * - Sample rate: if the device advertises only 44.1 kHz (e.g. `h1`, SLOOP in 44.1k mode),
         *   open natively at 44.1 kHz. If it advertises 48 kHz (or unspecified), prefer 48 kHz so
         *   Android's USB HAL doesn't trigger AudioFlinger's 48→44.1 kHz sinc resampler.
         * - Channels: if the device only exposes >2 channels (e.g. `h1`'s 10-channel interface),
         *   use `channelIndexMask` (full channel count first, then 0x03 stereo pair) before falling
         *   back to standard positional stereo/mono.
         */
        internal fun buildCaptureCandidates(
            deviceRates: IntArray,
            deviceChannels: IntArray,
            deviceIndexMasks: IntArray = IntArray(0),
        ): List<CaptureCandidate> {
            val primaryRate = when {
                deviceRates.isEmpty() -> 48_000
                48_000 in deviceRates -> 48_000
                44_100 in deviceRates -> 44_100
                else -> deviceRates.maxOrNull()?.coerceIn(16_000, 96_000) ?: 48_000
            }
            val rates = buildList {
                add(primaryRate)
                for (r in deviceRates.sortedDescending()) {
                    if (r in 16_000..96_000 && r !in this) add(r)
                }
                if (48_000 !in this) add(48_000)
                if (44_100 !in this) add(44_100)
            }
            val out = ArrayList<CaptureCandidate>()
            val hasStereo = 2 in deviceChannels
            val hasMono = 1 in deviceChannels
            val multiCh = deviceChannels.filter { it in 3..24 }.minOrNull()

            if (!hasStereo && !hasMono && multiCh != null) {
                // Multichannel-only USB interface (e.g. h1 = 10 channels): try 0x03 (hardware ch 1 & 2
                // cherry-pick) FIRST so Android's 8-channel AudioFlinger ceiling (FCC_8) isn't exceeded;
                // fall back to full channel index mask (extracting ch 1 & 2 in software) if needed.
                val fullMask = deviceIndexMasks.firstOrNull { Integer.bitCount(it) == multiCh }
                    ?: ((1 shl multiCh) - 1)
                for (r in rates.take(2)) {
                    out.add(CaptureCandidate(r, 2, 0x03))
                    out.add(CaptureCandidate(r, multiCh, fullMask))
                }
            } else if (hasStereo) {
                out.add(CaptureCandidate(primaryRate, 2, 0))
            } else if (hasMono) {
                out.add(CaptureCandidate(primaryRate, 1, 0))
            }

            // Standard fallbacks
            for (r in listOf(primaryRate, 48_000, 44_100).distinct()) {
                out.add(CaptureCandidate(r, 2, 0))
                out.add(CaptureCandidate(r, 1, 0))
            }
            return out.distinct()
        }

        /**
         * Extract hardware channels 1 & 2 (interleaved stereo master mix) from a [captureChannels]-channel
         * 16-bit little-endian PCM buffer (e.g. 10-channel `h1` USB audio → 2-channel stereo WAV).
         */
        internal fun extractStereoMaster(pcm: ByteArray, captureChannels: Int): ByteArray {
            if (captureChannels <= 2) return pcm
            val inStride = captureChannels * 2
            val frames = pcm.size / inStride
            if (frames <= 0) return ByteArray(0)
            val out = ByteArray(frames * 4)
            for (f in 0 until frames) {
                val src = f * inStride
                val dst = f * 4
                out[dst] = pcm[src]
                out[dst + 1] = pcm[src + 1]
                out[dst + 2] = pcm[src + 2]
                out[dst + 3] = pcm[src + 3]
            }
            return out
        }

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

/**
 * Streaming de-glitcher for USB Audio Class 1 short zero-pad packet underruns (e.g. 8–10 zero
 * frames inserted every 4–5 ms when the FM-1's asynchronous USB ring falls short of a 48 kHz
 * 1 ms USB packet and then resumes on the exact next audio sample N+1).
 *
 * Splices out the inserted zero frames so sample N flows straight into sample N+1 with zero phase
 * distortion, and computes [effectiveSampleRate] from the active audio span so pitch and Studio
 * Session stem sync stay exact.
 */
internal class UsbZeroGapRepairer(private val channels: Int) {
    private val frameBytes = channels * 2
    private var prevL = 0
    private var prevR = 0
    private var hasPrev = false
    private var pendingZeros = 0
    private var inLongSilence = false
    private var leftover = ByteArray(0)
    private var activeInputFrames = 0L
    private var activeEmittedFrames = 0L

    var repairedGaps: Int = 0
        private set
    var repairedFrames: Int = 0
        private set

    fun effectiveSampleRate(nominalRate: Int): Int {
        if (repairedGaps == 0 || activeInputFrames <= 0L) return nominalRate
        val ratio = activeEmittedFrames.toDouble() / activeInputFrames.toDouble()
        return (nominalRate * ratio).toInt().coerceIn((nominalRate * 85) / 100, nominalRate)
    }

    fun process(chunk: ByteArray): ByteArray {
        val data = if (leftover.isEmpty()) chunk else leftover + chunk
        val usable = (data.size / frameBytes) * frameBytes
        leftover = if (usable < data.size) data.copyOfRange(usable, data.size) else ByteArray(0)
        if (usable == 0) return ByteArray(0)

        val out = java.io.ByteArrayOutputStream(usable)
        var off = 0
        while (off < usable) {
            val l = ((data[off + 1].toInt() shl 8) or (data[off].toInt() and 0xFF)).toShort().toInt()
            val r = if (channels == 2) {
                ((data[off + 3].toInt() shl 8) or (data[off + 2].toInt() and 0xFF)).toShort().toInt()
            } else l
            off += frameBytes

            if (l == 0 && r == 0) {
                if (inLongSilence) {
                    writeFrame(out, 0, 0)
                } else {
                    pendingZeros++
                    if (pendingZeros > MAX_GAP_FRAMES) {
                        repeat(pendingZeros) { writeFrame(out, 0, 0) }
                        pendingZeros = 0
                        inLongSilence = true
                    }
                }
            } else {
                if (pendingZeros > 0) {
                    val active = maxOf(abs(prevL), abs(prevR), abs(l), abs(r)) >= SIGNAL_FLOOR
                    if (!inLongSilence && hasPrev && pendingZeros in MIN_GAP_FRAMES..MAX_GAP_FRAMES && active) {
                        repairedGaps++
                        repairedFrames += pendingZeros
                        activeInputFrames += pendingZeros
                    } else {
                        repeat(pendingZeros) { writeFrame(out, 0, 0) }
                        if (hasPrev && !inLongSilence) {
                            activeInputFrames += pendingZeros
                            activeEmittedFrames += pendingZeros
                        }
                    }
                    pendingZeros = 0
                }
                inLongSilence = false
                writeFrame(out, l, r)
                activeInputFrames++
                activeEmittedFrames++
                prevL = l
                prevR = r
                hasPrev = true
            }
        }
        return out.toByteArray()
    }

    fun finish(): ByteArray {
        if (pendingZeros == 0) return ByteArray(0)
        val out = java.io.ByteArrayOutputStream(pendingZeros * frameBytes)
        repeat(pendingZeros) { writeFrame(out, 0, 0) }
        pendingZeros = 0
        return out.toByteArray()
    }

    private fun writeFrame(out: java.io.ByteArrayOutputStream, l: Int, r: Int) {
        out.write(l and 0xFF)
        out.write((l shr 8) and 0xFF)
        if (channels == 2) {
            out.write(r and 0xFF)
            out.write((r shr 8) and 0xFF)
        }
    }

    companion object {
        private const val MIN_GAP_FRAMES = 2
        private const val MAX_GAP_FRAMES = 32
        private const val SIGNAL_FLOOR = 64
    }
}
