package com.markwhite.harbor

import com.markwhite.harbor.data.Catalog
import com.markwhite.harbor.data.CatalogFile
import com.markwhite.harbor.data.EditorStore
import com.markwhite.harbor.data.FirmwareEntry
import com.markwhite.harbor.data.HubEntry
import com.markwhite.harbor.data.HubFile
import com.markwhite.harbor.midi.MidiHub
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class EditorSupportTest {
    @Test
    fun catalogMergePropagatesHubEditorAndStockDefault() {
        val listed = CatalogFile(
            default = "felucca",
            firmwares = listOf(
                FirmwareEntry(id = "mvave", name = "M-VAVE stock", byo = true),
                FirmwareEntry(id = "felucca", name = "Felucca", hub = "felucca"),
            ),
        )
        val hub = HubFile(
            firmwares = listOf(
                HubEntry(
                    id = "felucca",
                    name = "Felucca",
                    pkg = "fw/felucca-1.6.1.fwsc",
                    product = "FM-1_916",
                    editor = "https://hugelton.github.io/Felucca/webapp/editor/",
                    ident = "FM-1_91\\d",
                ),
                HubEntry(
                    id = "zp12",
                    name = "zp12",
                    pkg = "fw/zp12-2.4.4.fwsc",
                    product = "FM-1_974",
                    editor = "https://zp12.designburgapps.com/editor/",
                ),
            ),
        )

        val merged = Catalog.merge(listed, hub)
        val byId = merged.firmwares.associateBy { it.id }

        assertEquals(Catalog.STOCK_EDITOR_URL, byId["mvave"]?.editor)
        assertEquals("https://hugelton.github.io/Felucca/webapp/editor/", byId["felucca"]?.editor)
        assertEquals("FM-1_91\\d", byId["felucca"]?.ident)
        assertEquals("https://zp12.designburgapps.com/editor/", byId["zp12"]?.editor)
    }

    @Test
    fun editorStoreNormalizesPathsAndExtractsRefs() {
        assertEquals("index.html", EditorStore.normalizeLocalPath("/"))
        assertEquals("Felucca/webapp/editor/index.html", EditorStore.normalizeLocalPath("/Felucca/webapp/editor/"))
        assertEquals("Felucca/webapp/editor/app.js", EditorStore.normalizeLocalPath("/Felucca/webapp/editor/app.js?v=2#top"))

        val html = """
            <link rel="stylesheet" href="./style.css">
            <script type="module" src="../shared/midi.js"></script>
            <img src="data:image/png;base64,AAA">
            <a href="#section">Anchor</a>
        """.trimIndent()
        val refs = EditorStore.extractHtmlRefs(html)
        assertEquals(listOf("./style.css", "../shared/midi.js"), refs)

        val base = URI("https://hugelton.github.io/Felucca/webapp/editor/index.html")
        val resolved = EditorStore.resolveRef(base, "../shared/midi.js")
        assertNotNull(resolved)
        assertEquals("https://hugelton.github.io/Felucca/webapp/shared/midi.js", resolved.toString())
        assertTrue(EditorStore.sameOrigin(base, resolved!!))

        val js = """import { x } from "./engine.js"; const m = await import("../lib/sysex.mjs");"""
        assertEquals(listOf("./engine.js", "../lib/sysex.mjs"), EditorStore.extractJsRefs(js))
    }

    @Test
    fun installerGuardDetectsFlasherUrls() {
        assertTrue(EditorStore.isInstallerUrl("https://hugelton.github.io/Felucca/webapp/installer/"))
        assertTrue(EditorStore.isInstallerUrl("https://hugelton.github.io/Felucca/webapp/index_pkg.html"))
        assertTrue(EditorStore.isInstallerUrl("https://thefirmwarehub.com/rescue/"))
        assertFalse(EditorStore.isInstallerUrl("https://hugelton.github.io/Felucca/webapp/editor/"))
        assertFalse(EditorStore.isInstallerUrl("https://fm1-editor.com/"))
    }

    @Test
    fun midiHubChunksLargeSysexCleanly() {
        val small = byteArrayOf(0xF0.toByte(), 0x7E, 0x7F, 0x06, 0x01, 0xF7.toByte())
        val smallChunks = MidiHub.chunkMidiBytes(small, 1024)
        assertEquals(1, smallChunks.size)
        assertArrayEquals(small, smallChunks[0])

        val large = ByteArray(2500) { (it and 0x7F).toByte() }
        large[0] = 0xF0.toByte()
        large[large.lastIndex] = 0xF7.toByte()
        val chunks = MidiHub.chunkMidiBytes(large, 1024)
        assertEquals(3, chunks.size)
        assertEquals(1024, chunks[0].size)
        assertEquals(1024, chunks[1].size)
        assertEquals(452, chunks[2].size)
        val reassembled = chunks[0] + chunks[1] + chunks[2]
        assertArrayEquals(large, reassembled)
    }
}
