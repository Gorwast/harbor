package com.markwhite.harbor.midi

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.os.BundleCompat
import com.markwhite.harbor.data.Settings
import com.markwhite.harbor.engine.NativeEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

enum class SourceKind { Usb, Bluetooth, Computer, App }

/** An external MIDI destination Harbor can drive (USB-C OTG / BLE MIDI / FM-1 hardware). */
data class MidiOutTarget(
    val id: Int,
    val name: String,
    val kind: SourceKind,
    val isFm1: Boolean,
    val connected: Boolean,
)

/** A MIDI source Harbor can play from (ui-spec §6.5). */
data class MidiSource(
    val id: Int,
    val key: String,
    val name: String,
    val kind: SourceKind,
    val enabled: Boolean,
    /** -1: as sent */
    val remap: Int,
    val connected: Boolean,
    /** time of the last non-real-time message (System.nanoTime), for the activity dot */
    val lastActivity: Long = 0,
    val mapping: DeviceMapping = DeviceMapping(),
)

/**
 * Every MIDI source on the system, opened when enabled and fed into the emulated MIDI IN (each
 * through its own parser in the engine, so merged sources stay well-formed).
 */
class MidiHub(private val context: Context, private val settings: Settings) {
    private val manager: MidiManager? = context.getSystemService(MidiManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    private val _sources = MutableStateFlow<List<MidiSource>>(emptyList())
    val sources: StateFlow<List<MidiSource>> = _sources
    /** System.nanoTime of the last message from any source (the MIDI chip's dot) */
    private val _activity = MutableStateFlow(0L)
    val activity: StateFlow<Long> = _activity
    /** USB connected to a computer but not in MIDI mode: show the "Set USB to MIDI" hint */
    private val _usbHint = MutableStateFlow(false)
    val usbHint: StateFlow<Boolean> = _usbHint
    /** Non-null with the device name whenever a physical M-VAVE FM-1 is connected over USB/BLE. */
    private val _fm1Connected = MutableStateFlow<String?>(null)
    val fm1Connected: StateFlow<String?> = _fm1Connected
    /** Connected MIDI output targets Harbor can drive (USB-C OTG / BLE MIDI). */
    private val _outTargets = MutableStateFlow<List<MidiOutTarget>>(emptyList())
    val outTargets: StateFlow<List<MidiOutTarget>> = _outTargets
    /** Whether 24 PPQN MIDI Clock & Transport sync is currently running. */
    private val _clockRunning = MutableStateFlow(false)
    val clockRunning: StateFlow<Boolean> = _clockRunning

    private val infos = ConcurrentHashMap<Int, MidiDeviceInfo>()
    private val open = ConcurrentHashMap<Int, Pair<MidiDevice, List<MidiOutputPort>>>()
    private val outPorts = ConcurrentHashMap<Int, MidiInputPort>()
    private val activityAt = ConcurrentHashMap<Int, Long>()
    private val clockExec = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "HarborMidiClock").apply { isDaemon = true } }
    private val editorSendExec = Executors.newSingleThreadExecutor { r -> Thread(r, "HarborMidiEditorTx").apply { isDaemon = true } }
    @Volatile private var editorDeviceId: Int? = null
    @Volatile private var editorCallback: ((ByteArray) -> Unit)? = null
    private val editorRxLock = Any()
    private val editorSysexBuf = java.io.ByteArrayOutputStream()
    private var inEditorSysex = false
    private var clockFuture: ScheduledFuture<*>? = null
    private var usbToComputer = false
    private var started = false

    fun start() {
        if (started || manager == null) return
        started = true
        // the transport-aware calls are API 33; before that every device is a byte stream, and the
        // old callback comes on a Handler, so it hops to the executor to keep the same thread
        if (Build.VERSION.SDK_INT >= 33) {
            manager.registerDeviceCallback(MidiManager.TRANSPORT_MIDI_BYTE_STREAM, executor, object : MidiManager.DeviceCallback() {
                override fun onDeviceAdded(device: MidiDeviceInfo) = added(device)
                override fun onDeviceRemoved(device: MidiDeviceInfo) = removed(device)
            })
            for (d in manager.getDevicesForTransport(MidiManager.TRANSPORT_MIDI_BYTE_STREAM)) added(d)
        } else {
            @Suppress("DEPRECATION")
            manager.registerDeviceCallback(object : MidiManager.DeviceCallback() {
                override fun onDeviceAdded(device: MidiDeviceInfo) = executor.execute { added(device) }
                override fun onDeviceRemoved(device: MidiDeviceInfo) = executor.execute { removed(device) }
            }, handler)
            @Suppress("DEPRECATION")
            for (d in manager.devices) added(d)
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(USB_STATE)
        }
        context.registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED)
        refreshUsbHint()
    }

    private fun kindOf(d: MidiDeviceInfo): SourceKind = when (d.type) {
        MidiDeviceInfo.TYPE_BLUETOOTH -> SourceKind.Bluetooth
        MidiDeviceInfo.TYPE_VIRTUAL -> SourceKind.App
        // the phone as a USB gadget: its port carries what the computer sends
        else -> if (isPeripheralPort(d)) SourceKind.Computer else SourceKind.Usb
    }

    private fun isPeripheralPort(d: MidiDeviceInfo): Boolean {
        val p = d.properties
        val name = p.getString(MidiDeviceInfo.PROPERTY_NAME).orEmpty()
        return d.type == MidiDeviceInfo.TYPE_USB && BundleCompat.getParcelable(p, MidiDeviceInfo.PROPERTY_USB_DEVICE, android.hardware.usb.UsbDevice::class.java) == null &&
            (name.contains("Peripheral", ignoreCase = true) || p.getString(MidiDeviceInfo.PROPERTY_MANUFACTURER).isNullOrBlank())
    }

    private fun keyOf(d: MidiDeviceInfo): String {
        val p = d.properties
        return listOf(d.type, p.getString(MidiDeviceInfo.PROPERTY_MANUFACTURER), p.getString(MidiDeviceInfo.PROPERTY_PRODUCT),
            p.getString(MidiDeviceInfo.PROPERTY_NAME), p.getString(MidiDeviceInfo.PROPERTY_SERIAL_NUMBER)).joinToString("|")
    }

    private fun nameOf(d: MidiDeviceInfo): String {
        if (isPeripheralPort(d)) return "USB Peripheral Port"
        val p = d.properties
        return p.getString(MidiDeviceInfo.PROPERTY_NAME)
            ?: listOfNotNull(p.getString(MidiDeviceInfo.PROPERTY_MANUFACTURER), p.getString(MidiDeviceInfo.PROPERTY_PRODUCT)).joinToString(" ").ifBlank { "MIDI device" }
    }

    private fun isOwn(d: MidiDeviceInfo): Boolean =
        d.type == MidiDeviceInfo.TYPE_VIRTUAL && BundleCompat.getParcelable(d.properties, "service_info", android.content.pm.ServiceInfo::class.java)?.packageName == context.packageName

    private fun added(d: MidiDeviceInfo) {
        // Track any non-self device that can send MIDI to us OR receive MIDI from us.
        if ((d.outputPortCount == 0 && d.inputPortCount == 0) || isOwn(d)) return
        infos[d.id] = d
        val key = keyOf(d)
        val enabled = settings.midiEnabled(key) ?: settings.autoEnableMidi.value.also { settings.setMidiEnabled(key, it) }
        publish()
        if (enabled) openDevice(d)
        if (kindOf(d) == SourceKind.Computer) refreshUsbHint()
    }

    private fun removed(d: MidiDeviceInfo) {
        infos.remove(d.id)
        closeDevice(d.id)
        publish()
        refreshUsbHint()
    }

    private fun openDevice(d: MidiDeviceInfo) {
        if (open.containsKey(d.id) || manager == null) return
        manager.openDevice(d, { device ->
            if (device == null) {
                Log.w(TAG, "could not open ${nameOf(d)}")
                return@openDevice
            }
            connect(d, device)
        }, handler)
    }

    private fun connect(d: MidiDeviceInfo, device: MidiDevice) {
        val source = d.id
        val key = keyOf(d)
        val mapping = settings.midiMapping(key, nameOf(d))
        NativeEngine.midiOpen(source, settings.midiRemap(key))
        NativeEngine.midiMap(source, mapping.toNativeRules(), mapping.knobMode.ordinal, mapping.sensitivity.ordinal)
        val ports = (0 until d.outputPortCount).mapNotNull { device.openOutputPort(it) }
        val receiver = object : MidiReceiver() {
            override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
                if (editorDeviceId == source) {
                    handleEditorIncoming(msg, offset, count)
                    val now = System.nanoTime()
                    activityAt[source] = now
                    _activity.value = now
                    return
                }
                // In Independent mode, external MIDI devices do not trigger Harbor's emulated synth.
                if (settings.midiOutMode.value == com.markwhite.harbor.data.MidiOutMode.Independent) return
                if (NativeEngine.midiData(source, msg, offset, count, timestamp)) {
                    val now = System.nanoTime()
                    activityAt[source] = now
                    _activity.value = now
                }
            }
        }
        ports.forEach { it.connect(receiver) }
        if (d.inputPortCount > 0) {
            device.openInputPort(0)?.let { outPorts[d.id] = it }
        }
        open[d.id] = device to ports
        publish()
    }

    private fun closeDevice(id: Int) {
        outPorts.remove(id)?.let { runCatching { it.close() } }
        val (device, ports) = open.remove(id) ?: return
        NativeEngine.midiClose(id) // release what it held: no stuck notes
        ports.forEach { runCatching { it.close() } }
        runCatching { device.close() }
        publish()
    }

    fun setEnabled(source: MidiSource, on: Boolean) {
        settings.setMidiEnabled(source.key, on)
        val d = infos[source.id] ?: return
        if (on) openDevice(d) else closeDevice(d.id)
        publish()
    }

    fun setRemap(source: MidiSource, ch: Int) {
        settings.setMidiRemap(source.key, ch)
        NativeEngine.midiRemap(source.id, ch)
        publish()
    }

    fun setMapping(source: MidiSource, mapping: DeviceMapping) {
        settings.setMidiMapping(source.key, mapping)
        NativeEngine.midiMap(source.id, mapping.toNativeRules(), mapping.knobMode.ordinal, mapping.sensitivity.ordinal)
        publish()
    }

    fun startLearn(sourceId: Int) = NativeEngine.midiLearnStart(sourceId)
    fun stopLearn() = NativeEngine.midiLearnStart(-1)
    fun setLearnMute(mute: Boolean) = NativeEngine.midiLearnMute(mute)

    /** Poll for a learned message: Note bindings keep their learned channel; CC bindings match any channel by default. */
    fun pollLearn(): MidiTrigger? {
        val raw = NativeEngine.midiLearnPoll() ?: return null
        if (raw.size < 4) return null
        val kind = if (raw[1] == 0) TriggerKind.Cc else TriggerKind.Note
        val ch = if (kind == TriggerKind.Note) raw[2].coerceIn(0, 15) else -1
        return MidiTrigger(kind = kind, number = raw[3].coerceIn(0, 127), channel = ch)
    }

    /** Connect a Bluetooth LE MIDI device found by a scan. */
    fun connectBluetooth(device: BluetoothDevice, done: (Boolean) -> Unit) {
        val m = manager ?: return done(false)
        m.openBluetoothDevice(device, { dev ->
            if (dev == null) return@openBluetoothDevice done(false)
            val info = dev.info
            infos[info.id] = info
            settings.setMidiEnabled(keyOf(info), true)
            connect(info, dev)
            done(true)
        }, handler)
    }

    fun panic() {
        NativeEngine.panic()
        sendAllNotesOff(settings.midiOutChannel.value)
    }

    // ---------------------------------------------------------- MIDI Out & Clock/Transport

    /** Send raw MIDI bytes to all open external MIDI output ports (e.g. physical FM-1). */
    fun sendRaw(bytes: ByteArray) {
        val ts = System.nanoTime()
        for (port in outPorts.values) {
            runCatching { port.send(bytes, 0, bytes.size, ts) }
        }
    }

    // ---------------------------------------------------------- Editor Raw SysEx Bridge

    /**
     * Route raw incoming MIDI/SysEx bytes from [deviceId] directly to [onMessage] (bypassing the
     * emulator and control mappings). Pass `null` to end the editor session.
     */
    fun setEditorDevice(deviceId: Int?, onMessage: ((ByteArray) -> Unit)?) {
        synchronized(editorRxLock) {
            editorDeviceId = deviceId
            editorCallback = onMessage
            editorSysexBuf.reset()
            inEditorSysex = false
        }
        if (deviceId != null) {
            infos[deviceId]?.let { d ->
                if (!open.containsKey(deviceId)) openDevice(d)
            }
        }
    }

    /** Send a complete MIDI or SysEx message to one specific physical device, chunking large SysEx safely. */
    fun sendToDevice(deviceId: Int, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        editorSendExec.execute {
            val port = outPorts[deviceId] ?: return@execute
            val chunks = chunkMidiBytes(bytes, MAX_EDITOR_SYSEX_CHUNK)
            for (i in chunks.indices) {
                val c = chunks[i]
                runCatching { port.send(c, 0, c.size, System.nanoTime()) }
                if (chunks.size > 1 && i + 1 < chunks.size) {
                    runCatching { Thread.sleep(2L) }
                }
            }
        }
    }

    /** Preferred connected physical FM-1 target (or null if none is connected). */
    fun preferredPhysicalTarget(): MidiOutTarget? =
        _outTargets.value.firstOrNull { it.isFm1 && it.connected }
            ?: _outTargets.value.firstOrNull { it.connected }

    private fun handleEditorIncoming(msg: ByteArray, offset: Int, count: Int) {
        val cb = editorCallback ?: return
        if (count <= 0) return
        val completed = mutableListOf<ByteArray>()
        synchronized(editorRxLock) {
            var i = offset
            val end = (offset + count).coerceAtMost(msg.size)
            while (i < end) {
                val b = msg[i].toInt() and 0xFF
                if (inEditorSysex) {
                    if (b >= 0xF8) {
                        // Real-time byte interleaved inside SysEx
                        completed.add(byteArrayOf(b.toByte()))
                    } else if (b == 0xF7) {
                        editorSysexBuf.write(0xF7)
                        completed.add(editorSysexBuf.toByteArray())
                        editorSysexBuf.reset()
                        inEditorSysex = false
                    } else if (b >= 0x80) {
                        // Aborted SysEx, new status byte starts
                        editorSysexBuf.reset()
                        inEditorSysex = false
                        continue
                    } else {
                        editorSysexBuf.write(b)
                    }
                    i++
                    continue
                }
                if (b == 0xF0) {
                    editorSysexBuf.reset()
                    editorSysexBuf.write(0xF0)
                    inEditorSysex = true
                    i++
                } else {
                    // Forward remaining non-SysEx bytes as a chunk (Android delivers framed messages)
                    var nextSysex = i + 1
                    while (nextSysex < end && (msg[nextSysex].toInt() and 0xFF) != 0xF0) nextSysex++
                    completed.add(msg.copyOfRange(i, nextSysex))
                    i = nextSysex
                }
            }
        }
        for (frame in completed) cb(frame)
    }

    fun sendNoteOn(note: Int, velocity: Int, channel: Int = settings.midiOutChannel.value) {
        val status = 0x90 or (channel and 0x0F)
        sendRaw(byteArrayOf(status.toByte(), (note and 0x7F).toByte(), velocity.coerceIn(1, 127).toByte()))
    }

    fun sendNoteOff(note: Int, channel: Int = settings.midiOutChannel.value) {
        val status = 0x80 or (channel and 0x0F)
        sendRaw(byteArrayOf(status.toByte(), (note and 0x7F).toByte(), 0))
    }

    fun sendAllNotesOff(channel: Int = settings.midiOutChannel.value) {
        val status = 0xB0 or (channel and 0x0F)
        sendRaw(byteArrayOf(status.toByte(), 123.toByte(), 0))
    }

    /** Start 24 PPQN MIDI Clock & Transport (sends MIDI Start 0xFA + periodic 0xF8 ticks). */
    @Synchronized
    fun startClock(bpm: Int = settings.midiClockBpm.value) {
        val clamped = bpm.coerceIn(40, 240)
        settings.setMidiClockBpm(clamped)
        clockFuture?.cancel(false)
        val periodNs = 60_000_000_000L / (clamped.toLong() * 24L)
        val startByte = byteArrayOf(0xFA.toByte())
        val tickByte = byteArrayOf(0xF8.toByte())
        sendRaw(startByte)
        // Also feed clock into Harbor's emulated FM-1 so Dual/Layered mode stays in lockstep.
        NativeEngine.midiData(CLOCK_SOURCE_ID, startByte, 0, 1, System.nanoTime())
        clockFuture = clockExec.scheduleAtFixedRate({
            sendRaw(tickByte)
            NativeEngine.midiData(CLOCK_SOURCE_ID, tickByte, 0, 1, System.nanoTime())
        }, periodNs, periodNs, TimeUnit.NANOSECONDS)
        _clockRunning.value = true
    }

    /** Stop MIDI Clock & Transport (sends MIDI Stop 0xFC). */
    @Synchronized
    fun stopClock() {
        clockFuture?.cancel(false)
        clockFuture = null
        if (_clockRunning.value) {
            val stopByte = byteArrayOf(0xFC.toByte())
            sendRaw(stopByte)
            NativeEngine.midiData(CLOCK_SOURCE_ID, stopByte, 0, 1, System.nanoTime())
        }
        _clockRunning.value = false
    }

    @Synchronized
    fun setClockBpm(bpm: Int) {
        val clamped = bpm.coerceIn(40, 240)
        settings.setMidiClockBpm(clamped)
        if (_clockRunning.value) {
            clockFuture?.cancel(false)
            val periodNs = 60_000_000_000L / (clamped.toLong() * 24L)
            val tickByte = byteArrayOf(0xF8.toByte())
            clockFuture = clockExec.scheduleAtFixedRate({
                sendRaw(tickByte)
                NativeEngine.midiData(CLOCK_SOURCE_ID, tickByte, 0, 1, System.nanoTime())
            }, periodNs, periodNs, TimeUnit.NANOSECONDS)
        }
    }

    private fun isFm1Device(d: MidiDeviceInfo): Boolean {
        val key = keyOf(d)
        if (settings.fm1DeviceKey.value == key) return true
        val p = d.properties
        val usb = BundleCompat.getParcelable(p, MidiDeviceInfo.PROPERTY_USB_DEVICE, android.hardware.usb.UsbDevice::class.java)
        val combined = listOfNotNull(
            p.getString(MidiDeviceInfo.PROPERTY_NAME),
            p.getString(MidiDeviceInfo.PROPERTY_MANUFACTURER),
            p.getString(MidiDeviceInfo.PROPERTY_PRODUCT),
            usb?.manufacturerName,
            usb?.productName,
        ).joinToString(" ")
        return DeviceMapping.isFm1Hardware(combined, usb?.vendorId ?: -1)
    }

    /** Manually mark or unmark a connected MIDI device as the user's physical FM-1 hardware. */
    fun setPinnedFm1(source: MidiSource, pinned: Boolean) {
        settings.setFm1DeviceKey(if (pinned) source.key else null)
        if (pinned && source.mapping.mappedCount == 0) {
            setMapping(source, DeviceMapping.FM1_HARDWARE)
        }
        publish()
    }

    /** Re-read activity times into the list (the screen calls this a few times a second). */
    fun publish() {
        val sorted = infos.values.sortedBy { it.id }
        _sources.value = sorted.filter { it.outputPortCount > 0 }.map { d ->
            val key = keyOf(d)
            val name = nameOf(d)
            MidiSource(
                id = d.id, key = key, name = name, kind = kindOf(d),
                enabled = settings.midiEnabled(key) ?: true, remap = settings.midiRemap(key),
                connected = open.containsKey(d.id), lastActivity = activityAt[d.id] ?: 0,
                mapping = settings.midiMapping(key, name),
            )
        }
        val targets = sorted.filter { it.inputPortCount > 0 }.map { d ->
            val name = nameOf(d)
            MidiOutTarget(
                id = d.id,
                name = name,
                kind = kindOf(d),
                isFm1 = isFm1Device(d),
                connected = outPorts.containsKey(d.id),
            )
        }
        _outTargets.value = targets
        _fm1Connected.value = sorted.firstOrNull { d ->
            isFm1Device(d) && (open.containsKey(d.id) || outPorts.containsKey(d.id))
        }?.let { nameOf(it) }
    }

    // ---------------------------------------------------------- USB connected to a computer

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == USB_STATE) {
                usbToComputer = i.getBooleanExtra("connected", false) && i.getBooleanExtra("configured", true)
            }
            refreshUsbHint()
        }
    }

    private fun refreshUsbHint() {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val onUsb = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) == BatteryManager.BATTERY_PLUGGED_USB
        val peripheral = infos.values.any { kindOf(it) == SourceKind.Computer }
        // a USB charger shows "plugged USB" too, but only a computer configures the USB link
        _usbHint.value = onUsb && usbToComputer && !peripheral
    }

    companion object {
        private const val TAG = "MidiHub"
        private const val CLOCK_SOURCE_ID = 9001
        const val MAX_EDITOR_SYSEX_CHUNK = 1024
        /** Split a MIDI/SysEx buffer into slices of at most [maxBytes] for Android's MidiInputPort. */
        fun chunkMidiBytes(bytes: ByteArray, maxBytes: Int = MAX_EDITOR_SYSEX_CHUNK): List<ByteArray> {
            if (bytes.size <= maxBytes) return listOf(bytes)
            val out = ArrayList<ByteArray>((bytes.size + maxBytes - 1) / maxBytes)
            var off = 0
            while (off < bytes.size) {
                val end = (off + maxBytes).coerceAtMost(bytes.size)
                out.add(bytes.copyOfRange(off, end))
                off = end
            }
            return out
        }
        /** UsbManager's sticky broadcast (hidden constant): extras "connected", "configured", "midi". */
        private const val USB_STATE = "android.hardware.usb.action.USB_STATE"
        val BLE_MIDI_SERVICE: java.util.UUID = java.util.UUID.fromString("03B80E5A-EDE8-4B33-A751-6CE34EC4C700")
    }
}
