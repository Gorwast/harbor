package com.markwhite.harbor.midi

import com.markwhite.harbor.data.MidiOutMode
import com.markwhite.harbor.data.Settings
import com.markwhite.harbor.engine.NativeEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import kotlin.random.Random

/** Diatonic and modal scales for the Chord, Strum, and Generative Arp overlay. */
enum class MusicalScale(val label: String, val intervals: IntArray) {
    Major("Maj", intArrayOf(0, 2, 4, 5, 7, 9, 11)),
    Minor("Min", intArrayOf(0, 2, 3, 5, 7, 8, 10)),
    Dorian("Dor", intArrayOf(0, 2, 3, 5, 7, 9, 10)),
    Lydian("Lyd", intArrayOf(0, 2, 4, 6, 7, 9, 11)),
    Phrygian("Phr", intArrayOf(0, 1, 3, 5, 7, 8, 10)),
    HarmonicMinor("HMin", intArrayOf(0, 2, 3, 5, 7, 8, 11)),
    Pentatonic("Pent", intArrayOf(0, 2, 4, 7, 9, 12, 14)),
}

enum class ChordVoicing(val label: String, val degreeOffsets: IntArray) {
    Triad("Tri", intArrayOf(0, 2, 4)),
    Seventh("7th", intArrayOf(0, 2, 4, 6)),
    Ninth("9th", intArrayOf(0, 2, 4, 6, 8)),
    Sus2("Sus2", intArrayOf(0, 1, 4)),
}

enum class ArpMode(val label: String) {
    Off("Chord"),
    Up("Arp ↑"),
    Down("Arp ↓"),
    UpDown("Arp ↕"),
    Random("Arp ?"),
    Generative("Gen"),
}

data class ExpressiveState(
    val root: Int = 0, // 0 = C .. 11 = B
    val scale: MusicalScale = MusicalScale.Minor,
    val voicing: ChordVoicing = ChordVoicing.Seventh,
    val arpMode: ArpMode = ArpMode.Off,
    val octave: Int = 3, // C3 = 48
    val slideModEnabled: Boolean = true,
    val tiltModEnabled: Boolean = false,
    val activeDegree: Int? = null,
    val lastDegree: Int = 0,
    val lastSlide: Float = 0f,
    val lastRoll: Float = 0f,
    val lastPitch: Float = 0f,
)

/** Pure music-theory & MIDI-encoding helpers (unit-testable without Android/JNI). */
object ExpressiveTheory {
    val NOTE_NAMES = arrayOf("C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B")
    private val ROMAN_UPPER = arrayOf("I", "II", "III", "IV", "V", "VI", "VII")
    private val ROMAN_LOWER = arrayOf("i", "ii", "iii", "iv", "v", "vi", "vii")

    /**
     * Build the MIDI note numbers for scale [degreeIndex] (0..6) in [scale] rooted at [root]
     * (0..11) in [baseOctave] (where octave 3 starts at C3 = 48).
     */
    fun chordNotes(
        root: Int,
        scale: MusicalScale,
        degreeIndex: Int,
        voicing: ChordVoicing,
        baseOctave: Int = 3,
    ): List<Int> {
        val baseMidi = ((baseOctave + 1) * 12) + (root.floorMod(12))
        val n = scale.intervals.size
        val deg = degreeIndex.floorMod(n)
        return voicing.degreeOffsets.map { off ->
            val idx = deg + off
            val octShift = Math.floorDiv(idx, n) * 12
            val semi = scale.intervals[idx.floorMod(n)]
            (baseMidi + semi + octShift).coerceIn(24, 108)
        }.distinct().sorted()
    }

    /** Compute a musically accurate Roman numeral label (`I`, `ii`, `iii`, `vii°`, etc.) for a scale degree. */
    fun romanLabel(scale: MusicalScale, degreeIndex: Int): String {
        val n = scale.intervals.size
        val deg = degreeIndex.floorMod(n)
        val rootSemi = scale.intervals[deg]
        fun semiAt(offset: Int): Int {
            val idx = deg + offset
            return scale.intervals[idx.floorMod(n)] + Math.floorDiv(idx, n) * 12
        }
        val third = semiAt(2) - rootSemi
        val fifth = semiAt(4) - rootSemi
        val minorThird = third <= 3
        val dimFifth = fifth == 6
        val augFifth = fifth == 8
        val base = if (minorThird) ROMAN_LOWER[deg % 7] else ROMAN_UPPER[deg % 7]
        return when {
            dimFifth -> "$base°"
            augFifth -> "$base+"
            else -> base
        }
    }

    /** Expand a chord into a 2-octave Omnichord-style strum palette. */
    fun strumPalette(chord: List<Int>): List<Int> {
        if (chord.isEmpty()) return emptyList()
        val upper = chord.map { (it + 12).coerceAtMost(108) }
        return (chord + upper).distinct().sorted()
    }

    /** Map normalized horizontal position [0f..1f] to a note in [palette], or null if empty. */
    fun strumNoteAt(palette: List<Int>, normalizedX: Float): Int? {
        if (palette.isEmpty()) return null
        val idx = (normalizedX.coerceIn(0f, 0.9999f) * palette.size).toInt().coerceIn(0, palette.lastIndex)
        return palette[idx]
    }

    /** Encode 14-bit MIDI Pitch Bend (`0xE0 | ch`, LSB, MSB) from normalized `[-1f..+1f]`. */
    fun encodePitchBend(channel: Int, normalized: Float): ByteArray {
        val clamped = normalized.coerceIn(-1f, 1f)
        val raw = (8192 + (clamped * 8191f).roundToInt()).coerceIn(0, 16383)
        val lsb = raw and 0x7F
        val msb = (raw shr 7) and 0x7F
        return byteArrayOf((0xE0 or (channel and 0x0F)).toByte(), lsb.toByte(), msb.toByte())
    }

    /** Encode MIDI Control Change (`0xB0 | ch`, cc, value). */
    fun encodeCc(channel: Int, cc: Int, value: Int): ByteArray =
        byteArrayOf((0xB0 or (channel and 0x0F)).toByte(), (cc and 0x7F).toByte(), value.coerceIn(0, 127).toByte())

    /** Encode MIDI Channel Pressure / Aftertouch (`0xD0 | ch`, pressure). */
    fun encodeChannelPressure(channel: Int, pressure: Int): ByteArray =
        byteArrayOf((0xD0 or (channel and 0x0F)).toByte(), pressure.coerceIn(0, 127).toByte())

    private fun Int.floorMod(m: Int): Int = ((this % m) + m) % m
}

/**
 * App-side expressive MIDI performance engine:
 * - Diatonic Chord pads
 * - Omnichord-style 2-octave Strum ribbon
 * - BPM-synced Arpeggiator & Euclidean Generative Arp
 * - 3D Touch vertical slide modulation (CC 74 Brightness + Channel Pressure)
 * - Gyroscope/Tilt modulation (Pitch Bend + Mod Wheel)
 *
 * All output is standard MIDI routed cleanly to Harbor's emulator and/or physical FM-1.
 */
class ExpressiveEngine(
    private val midi: MidiHub,
    private val settings: Settings,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(ExpressiveState())
    val state: StateFlow<ExpressiveState> = _state

    private data class HeldNote(val note: Int, val channel: Int, val sendEmu: Boolean, val sendHw: Boolean)

    private var nativeOpened = false
    private val heldNotes = LinkedHashMap<Int, HeldNote>()
    private val noteLock = Any()
    private var arpJob: Job? = null
    @Volatile private var arpGeneration = 0L
    private val strumJobs = java.util.concurrent.ConcurrentHashMap<Int, Job>()
    private var lastStrumIndex = -1
    private var lastSlideSentMs = 0L
    private var lastSlideVal = -1
    private var lastTiltSentMs = 0L
    private var lastBendRaw = 8192
    private var lastModVal = -1

    private fun ensureNativeOpen() {
        if (!nativeOpened) {
            nativeOpened = true
            NativeEngine.midiOpen(EXPRESSIVE_SOURCE_ID, -1)
        }
    }

    private fun channel(): Int = settings.midiOutChannel.value and 0x0F

    private fun dispatchMidi(bytes: ByteArray) {
        val mode = settings.midiOutMode.value
        val sendEmu = mode != MidiOutMode.HardwareOnly
        val sendHw = mode == MidiOutMode.DualLayered || mode == MidiOutMode.HardwareOnly
        if (sendEmu) {
            ensureNativeOpen()
            NativeEngine.midiData(EXPRESSIVE_SOURCE_ID, bytes, 0, bytes.size, System.nanoTime())
        }
        if (sendHw) {
            midi.sendRaw(bytes)
        }
    }

    private fun dispatchMidiTo(bytes: ByteArray, sendEmu: Boolean, sendHw: Boolean) {
        if (sendEmu) {
            ensureNativeOpen()
            NativeEngine.midiData(EXPRESSIVE_SOURCE_ID, bytes, 0, bytes.size, System.nanoTime())
        }
        if (sendHw) {
            midi.sendRaw(bytes)
        }
    }

    private fun sendNoteOn(note: Int, velocity: Int): HeldNote {
        val ch = channel()
        val mode = settings.midiOutMode.value
        val sendEmu = mode != MidiOutMode.HardwareOnly
        val sendHw = mode == MidiOutMode.DualLayered || mode == MidiOutMode.HardwareOnly
        dispatchMidiTo(byteArrayOf((0x90 or ch).toByte(), (note and 0x7F).toByte(), velocity.coerceIn(1, 127).toByte()), sendEmu, sendHw)
        return HeldNote(note, ch, sendEmu, sendHw)
    }

    private fun sendNoteOff(held: HeldNote) {
        dispatchMidiTo(byteArrayOf((0x80 or held.channel).toByte(), (held.note and 0x7F).toByte(), 0), held.sendEmu, held.sendHw)
    }

    // ---------------------------------------------------------- Configuration

    fun cycleRoot() {
        _state.value = _state.value.copy(root = (_state.value.root + 1) % 12)
    }

    fun cycleScale() {
        val all = MusicalScale.entries
        val next = all[(_state.value.scale.ordinal + 1) % all.size]
        _state.value = _state.value.copy(scale = next)
    }

    fun cycleVoicing() {
        val all = ChordVoicing.entries
        val next = all[(_state.value.voicing.ordinal + 1) % all.size]
        _state.value = _state.value.copy(voicing = next)
    }

    fun cycleArpMode() {
        val all = ArpMode.entries
        val next = all[(_state.value.arpMode.ordinal + 1) % all.size]
        releaseChord(null)
        _state.value = _state.value.copy(arpMode = next)
    }

    fun setSlideModEnabled(enabled: Boolean) {
        _state.value = _state.value.copy(slideModEnabled = enabled)
        if (!enabled) {
            lastSlideVal = -1
            dispatchMidi(ExpressiveTheory.encodeChannelPressure(channel(), 0))
        }
    }

    fun setTiltModEnabled(enabled: Boolean) {
        _state.value = _state.value.copy(tiltModEnabled = enabled)
        if (!enabled) {
            resetModulation()
        }
    }

    // ---------------------------------------------------------- Chord & Arp Pads

    fun pressChord(degree: Int) {
        val st = _state.value
        val notes = ExpressiveTheory.chordNotes(st.root, st.scale, degree, st.voicing, st.octave)
        _state.value = st.copy(activeDegree = degree, lastDegree = degree)

        if (st.arpMode == ArpMode.Off) {
            stopArp()
            synchronized(noteLock) {
                for (h in heldNotes.values) sendNoteOff(h)
                heldNotes.clear()
                for (n in notes) {
                    heldNotes[n] = sendNoteOn(n, 98)
                }
            }
        } else {
            startArp(notes, st.arpMode)
        }
    }

    fun releaseChord(degree: Int?) {
        val cur = _state.value.activeDegree
        if (degree != null && cur != degree) return
        _state.value = _state.value.copy(activeDegree = null)
        stopArp()
        synchronized(noteLock) {
            for (h in heldNotes.values) sendNoteOff(h)
            heldNotes.clear()
        }
    }

    private fun stopArp() {
        arpGeneration++
        arpJob?.cancel()
        arpJob = null
    }

    private fun startArp(notes: List<Int>, mode: ArpMode) {
        stopArp()
        if (notes.isEmpty()) return
        val palette = when (mode) {
            ArpMode.Up -> notes
            ArpMode.Down -> notes.reversed()
            ArpMode.UpDown -> if (notes.size > 2) notes + notes.subList(1, notes.size - 1).reversed() else notes
            ArpMode.Random, ArpMode.Generative -> notes
            ArpMode.Off -> return
        }
        // Euclidean-like 8-step accent/rest mask for Generative mode (5 hits in 8 steps).
        val euclidMask = booleanArrayOf(true, false, true, true, false, true, true, false)

        val gen = arpGeneration
        arpJob = scope.launch {
            var step = 0
            while (isActive) {
                val bpm = settings.midiClockBpm.value.coerceIn(40, 240)
                val stepMs = (60_000L / bpm / 4L).coerceIn(55L, 450L) // 1/16th note
                val gateMs = (stepMs * 72L) / 100L

                val shouldPlay = mode != ArpMode.Generative || euclidMask[step % euclidMask.size] || Random.nextFloat() < 0.28f
                if (shouldPlay) {
                    var note = when (mode) {
                        ArpMode.Random -> palette[Random.nextInt(palette.size)]
                        ArpMode.Generative -> {
                            val base = palette[step % palette.size]
                            if (Random.nextFloat() < 0.22f) (base + 12).coerceAtMost(108) else base
                        }
                        else -> palette[step % palette.size]
                    }
                    val vel = if (mode == ArpMode.Generative) {
                        if (step % 4 == 0) 114 else Random.nextInt(72, 104)
                    } else {
                        if (step % palette.size == 0) 108 else 90
                    }
                    synchronized(noteLock) {
                        if (arpGeneration != gen) return@launch
                        heldNotes.remove(note)?.let { sendNoteOff(it) }
                        heldNotes[note] = sendNoteOn(note, vel)
                    }
                    delay(gateMs)
                    synchronized(noteLock) {
                        heldNotes.remove(note)?.let { sendNoteOff(it) }
                    }
                    delay((stepMs - gateMs).coerceAtLeast(10L))
                } else {
                    delay(stepMs)
                }
                step++
            }
        }
    }

    // ---------------------------------------------------------- Omnichord Strum Strip

    fun strumMove(normalizedX: Float) {
        val st = _state.value
        val deg = st.activeDegree ?: st.lastDegree
        val chord = ExpressiveTheory.chordNotes(st.root, st.scale, deg, st.voicing, st.octave)
        val palette = ExpressiveTheory.strumPalette(chord)
        if (palette.isEmpty()) return
        val idx = (normalizedX.coerceIn(0f, 0.9999f) * palette.size).toInt().coerceIn(0, palette.lastIndex)
        if (idx == lastStrumIndex) return
        lastStrumIndex = idx
        val note = palette[idx]
        val vel = (84 + (normalizedX * 32f).roundToInt()).coerceIn(60, 120)
        strumJobs.remove(note)?.cancel()
        val held = sendNoteOn(note, vel)
        lateinit var job: Job
        job = scope.launch {
            try {
                delay(460L)
                sendNoteOff(held)
            } finally {
                strumJobs.remove(note, job)
            }
        }
        strumJobs[note] = job
    }

    fun strumRelease() {
        lastStrumIndex = -1
    }

    // ---------------------------------------------------------- 3D Touch Slide & Gyro Tilt

    /**
     * Vertical finger position on a held key (`0f` = top of key, `1f` = bottom).
     * Sliding upward opens filter brightness (CC 74) and increases channel aftertouch.
     */
    fun sendSlideMod(normalizedY: Float) {
        if (!_state.value.slideModEnabled) return
        val now = System.currentTimeMillis()
        if (now - lastSlideSentMs < 28L) return
        val amount = (1f - normalizedY.coerceIn(0f, 1f))
        val midiVal = (amount * 127f).roundToInt().coerceIn(0, 127)
        if (midiVal == lastSlideVal) return
        lastSlideSentMs = now
        lastSlideVal = midiVal
        val ch = channel()
        dispatchMidi(ExpressiveTheory.encodeCc(ch, 74, midiVal))
        dispatchMidi(ExpressiveTheory.encodeChannelPressure(ch, midiVal))
        _state.value = _state.value.copy(lastSlide = amount)
    }

    /**
     * Phone tilt from [MotionModulator]:
     * - [rollNorm] (`-1f..+1f`, left/right tilt) -> Pitch Bend (`0xE0`)
     * - [pitchNorm] (`0f..1f`, tilting top of phone up) -> Mod Wheel (`CC 1`) + Brightness (`CC 74`)
     */
    fun sendTiltMod(rollNorm: Float, pitchNorm: Float) {
        if (!_state.value.tiltModEnabled) return
        val now = System.currentTimeMillis()
        if (now - lastTiltSentMs < 33L) return
        lastTiltSentMs = now
        val ch = channel()
        val bendRaw = (8192 + (rollNorm.coerceIn(-1f, 1f) * 8191f).roundToInt()).coerceIn(0, 16383)
        if (kotlin.math.abs(bendRaw - lastBendRaw) >= 32 || (bendRaw == 8192 && lastBendRaw != 8192)) {
            lastBendRaw = bendRaw
            dispatchMidi(ExpressiveTheory.encodePitchBend(ch, rollNorm))
        }
        val modVal = (pitchNorm.coerceIn(0f, 1f) * 127f).roundToInt().coerceIn(0, 127)
        if (modVal != lastModVal) {
            lastModVal = modVal
            dispatchMidi(ExpressiveTheory.encodeCc(ch, 1, modVal))
        }
        _state.value = _state.value.copy(lastRoll = rollNorm, lastPitch = pitchNorm)
    }

    fun resetModulation() {
        val ch = channel()
        lastBendRaw = 8192
        lastModVal = 0
        dispatchMidi(ExpressiveTheory.encodePitchBend(ch, 0f))
        dispatchMidi(ExpressiveTheory.encodeCc(ch, 1, 0))
        dispatchMidi(ExpressiveTheory.encodeChannelPressure(ch, 0))
        _state.value = _state.value.copy(lastRoll = 0f, lastPitch = 0f)
    }

    fun releaseAll() {
        releaseChord(null)
        strumRelease()
        resetModulation()
    }

    fun close() {
        releaseAll()
        for ((_, job) in strumJobs) job.cancel()
        strumJobs.clear()
        scope.cancel()
        if (nativeOpened) {
            nativeOpened = false
            NativeEngine.midiClose(EXPRESSIVE_SOURCE_ID)
        }
    }

    companion object {
        private const val EXPRESSIVE_SOURCE_ID = 9002
    }
}
