package com.markwhite.harbor

import com.markwhite.harbor.midi.ChordVoicing
import com.markwhite.harbor.midi.ExpressiveTheory
import com.markwhite.harbor.midi.MusicalScale
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpressiveEngineTest {

    @Test
    fun majorTriadsAndRomanLabelsMatchMusicTheory() {
        // C Major (root = 0, octave 3 -> C3 = 48)
        val cMaj = ExpressiveTheory.chordNotes(0, MusicalScale.Major, 0, ChordVoicing.Triad, 3)
        assertEquals(listOf(48, 52, 55), cMaj) // C3, E3, G3
        assertEquals("I", ExpressiveTheory.romanLabel(MusicalScale.Major, 0))

        val dMin = ExpressiveTheory.chordNotes(0, MusicalScale.Major, 1, ChordVoicing.Triad, 3)
        assertEquals(listOf(50, 53, 57), dMin) // D3, F3, A3
        assertEquals("ii", ExpressiveTheory.romanLabel(MusicalScale.Major, 1))

        val bDim = ExpressiveTheory.chordNotes(0, MusicalScale.Major, 6, ChordVoicing.Triad, 3)
        assertEquals(listOf(59, 62, 65), bDim) // B3, D4, F4
        assertEquals("vii°", ExpressiveTheory.romanLabel(MusicalScale.Major, 6))
    }

    @Test
    fun minorSeventhAndStrumPaletteSpanTwoOctaves() {
        // A Minor (root = 9, octave 3 -> A3 = 57)
        val aMin7 = ExpressiveTheory.chordNotes(9, MusicalScale.Minor, 0, ChordVoicing.Seventh, 3)
        assertEquals(listOf(57, 60, 64, 67), aMin7) // A3, C4, E4, G4
        assertEquals("i", ExpressiveTheory.romanLabel(MusicalScale.Minor, 0))

        val palette = ExpressiveTheory.strumPalette(aMin7)
        assertEquals(listOf(57, 60, 64, 67, 69, 72, 76, 79), palette)
        assertEquals(57, ExpressiveTheory.strumNoteAt(palette, 0f))
        assertEquals(79, ExpressiveTheory.strumNoteAt(palette, 1f))
        assertTrue(ExpressiveTheory.strumNoteAt(palette, 0.5f) in palette)
    }

    @Test
    fun midiEncodersProduceValidBytes() {
        // Center pitch bend (0f -> 8192 = 0x2000 -> LSB 0x00, MSB 0x40)
        assertArrayEquals(
            byteArrayOf(0xE0.toByte(), 0x00, 0x40),
            ExpressiveTheory.encodePitchBend(0, 0f),
        )
        // Max pitch bend (+1f -> 16383 = 0x3FFF -> LSB 0x7F, MSB 0x7F)
        assertArrayEquals(
            byteArrayOf(0xE2.toByte(), 0x7F, 0x7F),
            ExpressiveTheory.encodePitchBend(2, 1f),
        )
        // CC 74 (Brightness) on channel 1
        assertArrayEquals(
            byteArrayOf(0xB1.toByte(), 74, 100),
            ExpressiveTheory.encodeCc(1, 74, 100),
        )
        // Channel pressure on channel 0
        assertArrayEquals(
            byteArrayOf(0xD0.toByte(), 64),
            ExpressiveTheory.encodeChannelPressure(0, 64),
        )
    }
}
