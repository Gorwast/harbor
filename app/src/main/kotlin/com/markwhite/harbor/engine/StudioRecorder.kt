package com.markwhite.harbor.engine

import android.content.Context
import com.markwhite.harbor.data.RecordSource
import com.markwhite.harbor.data.Recordings
import com.markwhite.harbor.data.Settings
import com.markwhite.harbor.data.WavMixer
import com.markwhite.harbor.midi.MidiHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class StudioRecordingState(
    val active: Boolean = false,
    val source: RecordSource = RecordSource.Emulated,
    val mixing: Boolean = false,
    val elapsedMs: Long = 0L,
    val hwPeak: Float = 0f,
    val hwInputLabel: String = "USB / Line-in",
    val hwDiagnostics: String = "",
    val hwGapsRepaired: Int = 0,
    val thruActive: Boolean = false,
    val thruGain: Float = 1.0f,
    val thruDrive: Float = 0.0f,
    val thruDelay: Float = 0.0f,
    val error: String? = null,
)

/**
 * App-scoped recording coordinator unifying Emulated FM-1, Physical FM-1 (USB audio / line-in),
 * and simultaneous Studio Session recording (Emulated + Physical + soft-limited stereo Mix).
 */
class StudioRecorder(
    private val context: Context,
    private val harbor: Harbor,
    private val midi: MidiHub,
    private val recordings: Recordings,
    private val settings: Settings,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    val hardware = HardwareRecorder(context, recordings)

    private val _state = MutableStateFlow(StudioRecordingState())
    val state: StateFlow<StudioRecordingState> = _state

    private var activeSource: RecordSource? = null
    private var sessionBaseName: String = ""
    private var sessionArtist: String = "Studio Session"
    private var startedClock: Boolean = false

    init {
        // Mirror live HardwareRecorder telemetry (elapsed time, peak meter, input label).
        scope.launch {
            hardware.state.collect { hw ->
                val cur = _state.value
                if (activeSource == RecordSource.Hardware || activeSource == RecordSource.StudioBoth) {
                    _state.value = cur.copy(
                        elapsedMs = hw.elapsedMs,
                        hwPeak = hw.peak,
                        hwInputLabel = hw.inputLabel,
                        hwDiagnostics = hw.diagnostics,
                        hwGapsRepaired = hw.gapsRepaired,
                        error = hw.error,
                    )
                    if (hw.error != null && !hw.recording && cur.active) {
                        val failedSrc = activeSource
                        activeSource = null
                        if (failedSrc == RecordSource.StudioBoth) {
                            harbor.stopRecordingStem()
                        }
                        if (startedClock) {
                            midi.stopClock()
                            startedClock = false
                        }
                        _state.value = _state.value.copy(
                            active = false,
                            elapsedMs = 0L,
                            hwPeak = 0f,
                            thruActive = false,
                        )
                    }
                } else if (!cur.active) {
                    _state.value = cur.copy(
                        hwInputLabel = hw.inputLabel,
                        hwDiagnostics = hw.diagnostics.ifBlank { cur.hwDiagnostics },
                        hwGapsRepaired = hw.gapsRepaired,
                    )
                }
            }
        }
        // Mirror Harbor's native recording state when recording Emulated-only.
        scope.launch {
            harbor.recording.collect { rec ->
                if (activeSource == RecordSource.Emulated && rec == null && _state.value.active) {
                    activeSource = null
                    _state.value = _state.value.copy(active = false, elapsedMs = 0L)
                }
            }
        }
    }

    val isRecording: Boolean
        get() = _state.value.active || harbor.isRecording || hardware.state.value.recording

    /** True when the given [source] requires `Manifest.permission.RECORD_AUDIO`. */
    fun needsAudioPermission(source: RecordSource = settings.recordSource.value): Boolean =
        source == RecordSource.Hardware || source == RecordSource.StudioBoth

    /** Toggle live FM-1 USB Audio Thru so you hear your physical FM-1 through Harbor's AAudio output. */
    fun setThruEnabled(enabled: Boolean) {
        scope.launch {
            lock.withLock {
                val cur = _state.value
                if (enabled) {
                    harbor.ensureStarted()
                    hardware.setThruParams(true, cur.thruGain, cur.thruDrive, cur.thruDelay)
                    val ok = if (activeSource == RecordSource.Hardware || activeSource == RecordSource.StudioBoth) {
                        // Only Direct USB UAC1 feeds ThruProducer; AudioRecord fallback does not.
                        hardware.isDirectUsbActive()
                    } else {
                        hardware.startMonitor()
                    }
                    if (!ok) {
                        hardware.setThruParams(false, cur.thruGain, cur.thruDrive, cur.thruDelay)
                    }
                    _state.value = _state.value.copy(
                        thruActive = ok,
                        error = if (ok) null else (hardware.state.value.error ?: "Live Thru requires Direct USB UAC1 audio."),
                    )
                } else {
                    hardware.stopMonitor()
                    hardware.setThruParams(false, cur.thruGain, cur.thruDrive, cur.thruDelay)
                    _state.value = _state.value.copy(thruActive = false)
                }
            }
        }
    }

    /** Adjust live FM-1 USB Audio Thru gain & Stereo FX bus (tape drive, ping-pong delay). */
    fun setThruFx(gain: Float = _state.value.thruGain, drive: Float = _state.value.thruDrive, delay: Float = _state.value.thruDelay) {
        val g = gain.coerceIn(0f, 2f)
        val d = drive.coerceIn(0f, 1f)
        val dm = delay.coerceIn(0f, 0.75f)
        hardware.setThruParams(_state.value.thruActive, g, d, dm)
        _state.value = _state.value.copy(thruGain = g, thruDrive = d, thruDelay = dm)
    }

    fun start(source: RecordSource = settings.recordSource.value) {
        scope.launch {
            lock.withLock {
                if (activeSource != null) return@withLock
                val autoClock = settings.autoSyncClockOnRecord.value && !midi.clockRunning.value
                when (source) {
                    RecordSource.Emulated -> {
                        if (harbor.docked.value == null) {
                            harbor.emitEvent(HarborEvent.Message("Dock a firmware first to record emulated audio."))
                            return@withLock
                        }
                        if (autoClock) {
                            midi.startClock(settings.midiClockBpm.value)
                            startedClock = true
                        }
                        activeSource = RecordSource.Emulated
                        _state.value = StudioRecordingState(active = true, source = source)
                        harbor.startRecording()
                    }
                    RecordSource.Hardware -> {
                        val artist = midi.fm1Connected.value ?: "FM-1 Hardware"
                        val name = recordings.nameFor(artist)
                        if (autoClock) {
                            midi.startClock(settings.midiClockBpm.value)
                            startedClock = true
                        }
                        val ok = hardware.start(label = artist, customName = name, repairZeroGaps = settings.usbGapRepair.value)
                        if (ok) {
                            activeSource = RecordSource.Hardware
                            sessionBaseName = name
                            sessionArtist = artist
                            _state.value = StudioRecordingState(active = true, source = source, hwInputLabel = hardware.state.value.inputLabel)
                        } else {
                            if (startedClock) { midi.stopClock(); startedClock = false }
                            val err = hardware.state.value.error ?: "Couldn't start hardware audio capture."
                            harbor.emitEvent(HarborEvent.Message(err))
                            _state.value = StudioRecordingState(error = err)
                        }
                    }
                    RecordSource.StudioBoth -> {
                        if (harbor.docked.value == null) {
                            harbor.emitEvent(HarborEvent.Message("Dock a firmware first to record a Studio Session."))
                            return@withLock
                        }
                        val fwName = harbor.docked.value?.let { it.entry?.name ?: it.pkg.name } ?: "Harbor"
                        val artist = "$fwName + FM-1"
                        val base = recordings.nameFor(artist)
                        if (autoClock) {
                            midi.startClock(settings.midiClockBpm.value)
                            startedClock = true
                        }
                        val hwOk = hardware.start(label = artist, customName = "$base (FM-1)", repairZeroGaps = settings.usbGapRepair.value)
                        if (!hwOk) {
                            if (startedClock) { midi.stopClock(); startedClock = false }
                            val err = hardware.state.value.error ?: "Couldn't open USB / line-in audio input."
                            harbor.emitEvent(HarborEvent.Message(err))
                            _state.value = StudioRecordingState(error = err)
                            return@withLock
                        }
                        val harborUri = harbor.startRecordingStem("$base (Harbor)", artist)
                        if (harborUri == null) {
                            hardware.stop()
                            if (startedClock) { midi.stopClock(); startedClock = false }
                            harbor.emitEvent(HarborEvent.Message("Couldn't start Harbor stem recording."))
                            return@withLock
                        }
                        activeSource = RecordSource.StudioBoth
                        sessionBaseName = base
                        sessionArtist = artist
                        _state.value = StudioRecordingState(active = true, source = source, hwInputLabel = hardware.state.value.inputLabel)
                    }
                }
            }
        }
    }

    fun stop() {
        scope.launch {
            lock.withLock {
                val src = activeSource ?: run {
                    if (harbor.isRecording) harbor.stopRecording()
                    return@withLock
                }
                if (startedClock) {
                    midi.stopClock()
                    startedClock = false
                }
                when (src) {
                    RecordSource.Emulated -> {
                        activeSource = null
                        _state.value = _state.value.copy(active = false, elapsedMs = 0L)
                        harbor.stopRecording()
                    }
                    RecordSource.Hardware -> {
                        val name = sessionBaseName
                        val uri = hardware.stop()
                        activeSource = null
                        val keepThru = _state.value.thruActive && hardware.startMonitor()
                        if (_state.value.thruActive && !keepThru) {
                            hardware.setThruParams(false, _state.value.thruGain, _state.value.thruDrive, _state.value.thruDelay)
                        }
                        _state.value = _state.value.copy(active = false, elapsedMs = 0L, hwPeak = 0f, thruActive = keepThru)
                        if (uri != null) {
                            harbor.emitEvent(HarborEvent.Recorded(name, uri, 0L, "wav", "audio/x-wav"))
                        } else {
                            harbor.emitEvent(HarborEvent.Message("Nothing was captured from hardware audio."))
                        }
                    }
                    RecordSource.StudioBoth -> {
                        val base = sessionBaseName
                        val artist = sessionArtist
                        _state.value = _state.value.copy(active = false, mixing = true, hwPeak = 0f)
                        val hwUri = hardware.stop()
                        val harborRes = harbor.stopRecordingStem()
                        activeSource = null
                        val keepThru = _state.value.thruActive && hardware.startMonitor()
                        if (_state.value.thruActive && !keepThru) {
                            hardware.setThruParams(false, _state.value.thruGain, _state.value.thruDrive, _state.value.thruDelay)
                        }
                        _state.value = _state.value.copy(thruActive = keepThru)
                        if (harborRes != null && hwUri != null) {
                            val mixName = "$base (Mix)"
                            val mixed = WavMixer.mixStems(context, recordings, harborRes.first, hwUri, mixName, artist)
                            _state.value = _state.value.copy(mixing = false, elapsedMs = 0L)
                            mixed.fold(
                                { mixUri ->
                                    harbor.emitEvent(HarborEvent.Recorded(mixName, mixUri, harborRes.second / 44_100, "wav", "audio/x-wav"))
                                },
                                {
                                    harbor.emitEvent(HarborEvent.Message("Saved both stems (Harbor + FM-1), but mixing failed."))
                                },
                            )
                        } else {
                            _state.value = _state.value.copy(mixing = false, elapsedMs = 0L)
                            harbor.emitEvent(HarborEvent.Message("Studio session stopped (partial take saved if audio was captured)."))
                        }
                    }
                }
            }
        }
    }
}
