package com.markwhite.harbor.engine

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Parsed USB Audio Class 1 (UAC1) Type-I PCM capture streaming interface. */
data class Uac1StreamInfo(
    val interfaceNumber: Int,
    val altSetting: Int,
    val endpointAddress: Int,
    val maxPacketSize: Int,
    val channels: Int,
    val sampleBytes: Int,
    val rates: List<Int>,
    val rateControl: Boolean,
) {
    /** Choose the cleanest native sample rate (preferring 44.1 kHz to match FM-1 firmwares & Harbor). */
    fun preferredRate(): Int = when {
        44_100 in rates -> 44_100
        48_000 in rates -> 48_000
        rates.isNotEmpty() -> rates.first()
        else -> 44_100
    }
}

/** Active direct-USB UAC1 capture session opened via Android's [UsbManager]. */
class DirectUsbSession(
    val deviceName: String,
    val stream: Uac1StreamInfo,
    val sampleRate: Int,
    private val conn: UsbDeviceConnection,
    private val streamingIface: UsbInterface,
    private val zeroAltIface: UsbInterface?,
) {
    val usbFd: Int get() = conn.fileDescriptor

    fun close() {
        runCatching { zeroAltIface?.let { conn.setInterface(it) } }
        runCatching { conn.releaseInterface(streamingIface) }
        runCatching { conn.close() }
    }
}

/**
 * Discovers class-compliant USB Audio Class 1 (UAC1) capture devices (such as M-VAVE FM-1 running
 * `h1`, SLOOP, Felucca, zp12, etc.), requests standard Android USB Host permission if needed, and
 * claims ONLY the Audio Streaming interface (`subclass 2`) so USB-MIDI (`subclass 3`) stays active.
 */
object UsbAudioDiscovery {
    private const val ACTION_USB_PERMISSION = "app.harborsynth.USB_AUDIO_PERMISSION"
    private const val USB_SUBCLASS_AUDIOSTREAMING = 2

    fun findCaptureDevice(context: Context): UsbDevice? {
        val mgr = context.getSystemService(UsbManager::class.java) ?: return null
        return mgr.deviceList.values.firstOrNull { hasAudioCaptureInterface(it) }
    }

    fun hasAudioCaptureInterface(device: UsbDevice): Boolean {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
                iface.interfaceSubclass == USB_SUBCLASS_AUDIOSTREAMING
            ) {
                for (e in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(e)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC && ep.direction == UsbConstants.USB_DIR_IN) {
                        return true
                    }
                }
            }
        }
        return false
    }

    /** Request USB host permission synchronously (call from a background thread). */
    fun ensurePermission(context: Context, device: UsbDevice, timeoutSeconds: Long = 15L): Boolean {
        val mgr = context.getSystemService(UsbManager::class.java) ?: return false
        if (mgr.hasPermission(device)) return true
        val latch = CountDownLatch(1)
        var granted = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action == ACTION_USB_PERMISSION) {
                    granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    latch.countDown()
                }
            }
        }
        val filter = IntentFilter(ACTION_USB_PERMISSION)
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        return try {
            val flags = if (Build.VERSION.SDK_INT >= 31) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getBroadcast(context, 0, Intent(ACTION_USB_PERMISSION).setPackage(context.packageName), flags)
            mgr.requestPermission(device, pi)
            latch.await(timeoutSeconds, TimeUnit.SECONDS)
            granted || mgr.hasPermission(device)
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    /**
     * Open [device], parse its UAC1 descriptors, claim ONLY the Audio Streaming interface
     * (`force = true` detaches `snd-usb-audio` while preserving USB-MIDI), select the isochronous
     * alternate setting, and configure the native sample rate via `SET_CUR`.
     */
    fun openSession(context: Context, device: UsbDevice): Result<DirectUsbSession> = runCatching {
        val mgr = context.getSystemService(UsbManager::class.java) ?: error("UsbManager unavailable")
        if (!ensurePermission(context, device)) {
            error("USB audio permission denied for ${device.productName ?: "USB device"}")
        }
        val conn = mgr.openDevice(device) ?: error("Could not open USB device ${device.productName ?: device.deviceName}")
        try {
            val raw = conn.rawDescriptors ?: error("USB device returned no raw descriptors")
            val stream = parseUac1CaptureStream(raw) ?: error("No UAC1 PCM capture stream found in USB descriptors")
            var streamingIface: UsbInterface? = null
            var zeroAltIface: UsbInterface? = null
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.id == stream.interfaceNumber) {
                    if (iface.alternateSetting == stream.altSetting) streamingIface = iface
                    if (iface.alternateSetting == 0) zeroAltIface = iface
                }
            }
            val targetIface = streamingIface ?: error("USB interface ${stream.interfaceNumber} alt ${stream.altSetting} not found")
            if (!conn.claimInterface(targetIface, true)) {
                error("Could not claim USB audio interface ${stream.interfaceNumber}")
            }
            if (!conn.setInterface(targetIface)) {
                conn.releaseInterface(targetIface)
                error("Could not select USB audio alt setting ${stream.altSetting}")
            }
            var rate = stream.preferredRate()
            if (stream.rateControl) {
                val rateBytes = byteArrayOf(
                    (rate and 0xFF).toByte(),
                    ((rate shr 8) and 0xFF).toByte(),
                    ((rate shr 16) and 0xFF).toByte(),
                )
                // UAC1 SET_CUR (0x01) to endpoint (0x22) for SAMPLING_FREQ_CONTROL (wValue = 0x0100)
                val rc = conn.controlTransfer(0x22, 0x01, 0x0100, stream.endpointAddress, rateBytes, 3, 1000)
                if (rc < 0) {
                    // Query GET_CUR (0x81) from endpoint (0xA2) so WAV header & resampler match actual rate.
                    val getBytes = ByteArray(3)
                    val grc = conn.controlTransfer(0xA2, 0x81, 0x0100, stream.endpointAddress, getBytes, 3, 1000)
                    if (grc >= 3) {
                        val actual = (getBytes[0].toInt() and 0xFF) or
                            ((getBytes[1].toInt() and 0xFF) shl 8) or
                            ((getBytes[2].toInt() and 0xFF) shl 16)
                        if (actual in 8_000..192_000) rate = actual
                    }
                    EventLog.w("uac1: SET_CUR returned $rc; using rate=$rate Hz")
                }
            }
            val name = device.productName?.takeIf { it.isNotBlank() } ?: "USB Audio"
            DirectUsbSession(name, stream, rate, conn, targetIface, zeroAltIface)
        } catch (t: Throwable) {
            runCatching { conn.close() }
            throw t
        }
    }

    /**
     * Parse a raw USB descriptor dump (`UsbDeviceConnection.rawDescriptors`, containing device +
     * configuration descriptors) for the first UAC1 Type-I PCM Audio Streaming capture interface
     * with an isochronous IN endpoint.
     */
    fun parseUac1CaptureStream(raw: ByteArray): Uac1StreamInfo? {
        var i = 0
        var curIface = -1
        var curAlt = 0
        var inAudioStreaming = false
        var hasOut = false
        var channels = 0
        var sampleBytes = 0
        var rates = emptyList<Int>()
        var epAddr = 0
        var maxPacket = 0
        var rateControl = false
        var pendingEp = false

        fun finishCurrent(): Uac1StreamInfo? {
            if (!inAudioStreaming || hasOut || epAddr == 0 || maxPacket <= 0 || channels <= 0 || sampleBytes !in 2..3) {
                return null
            }
            return Uac1StreamInfo(
                interfaceNumber = curIface,
                altSetting = curAlt,
                endpointAddress = epAddr,
                maxPacketSize = maxPacket,
                channels = channels,
                sampleBytes = sampleBytes,
                rates = rates,
                rateControl = rateControl,
            )
        }

        while (i + 2 <= raw.size) {
            val len = raw[i].toInt() and 0xFF
            val type = raw[i + 1].toInt() and 0xFF
            if (len < 2 || i + len > raw.size) break
            when (type) {
                4 if len >= 9 -> {
                    finishCurrent()?.let { return it }
                    val cls = raw[i + 5].toInt() and 0xFF
                    val sub = raw[i + 6].toInt() and 0xFF
                    inAudioStreaming = (cls == 1 && sub == 2)
                    curIface = raw[i + 2].toInt() and 0xFF
                    curAlt = raw[i + 3].toInt() and 0xFF
                    hasOut = false
                    channels = 0
                    sampleBytes = 0
                    rates = emptyList()
                    epAddr = 0
                    maxPacket = 0
                    rateControl = false
                    pendingEp = false
                }
                0x24 if inAudioStreaming && len >= 8 -> {
                    val subtype = raw[i + 2].toInt() and 0xFF
                    val fmtType = raw[i + 3].toInt() and 0xFF
                    if (subtype == 2 && fmtType == 1) {
                        channels = raw[i + 4].toInt() and 0xFF
                        sampleBytes = raw[i + 5].toInt() and 0xFF
                        val n = raw[i + 7].toInt() and 0xFF
                        fun u24(off: Int): Int =
                            (raw[off].toInt() and 0xFF) or
                                ((raw[off + 1].toInt() and 0xFF) shl 8) or
                                ((raw[off + 2].toInt() and 0xFF) shl 16)
                        rates = if (n == 0 && len >= 14) {
                            val lo = u24(i + 8)
                            val hi = u24(i + 11)
                            buildList {
                                if (44_100 in lo..hi) add(44_100)
                                if (48_000 in lo..hi) add(48_000)
                                if (isEmpty()) add(lo)
                            }
                        } else {
                            (0 until n).mapNotNull { k ->
                                val off = i + 8 + k * 3
                                if (off + 3 <= i + len) u24(off) else null
                            }
                        }
                    }
                    pendingEp = false
                }
                5 if inAudioStreaming && len >= 7 -> {
                    val attrs = raw[i + 3].toInt() and 0x03
                    if (attrs == 1) { // Isochronous
                        val addr = raw[i + 2].toInt() and 0xFF
                        if ((addr and 0x80) == 0) {
                            hasOut = true
                            pendingEp = false
                        } else if (epAddr == 0) {
                            epAddr = addr
                            maxPacket = (raw[i + 4].toInt() and 0xFF) or ((raw[i + 5].toInt() and 0xFF) shl 8)
                            pendingEp = true
                        }
                    } else {
                        pendingEp = false
                    }
                }
                0x25 if inAudioStreaming && pendingEp && len >= 4 -> {
                    val subtype = raw[i + 2].toInt() and 0xFF
                    if (subtype == 1) { // EP_GENERAL
                        rateControl = (raw[i + 3].toInt() and 1) != 0
                    }
                    pendingEp = false
                }
                else -> pendingEp = false
            }
            i += len
        }
        return finishCurrent()
    }
}
