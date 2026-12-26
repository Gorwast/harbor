package com.markwhite.harbor.ui.editor

import android.content.Context
import android.util.Base64
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.markwhite.harbor.data.EditorStore
import com.markwhite.harbor.engine.Harbor
import com.markwhite.harbor.engine.NativeEngine
import com.markwhite.harbor.midi.MidiHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** Which FM-1 the in-app web editor is talking to. */
sealed interface EditorTarget {
    data object Emulator : EditorTarget
    data class Physical(val deviceId: Int, val name: String) : EditorTarget
}

/** A file exported from the web editor via a `blob:` download link. */
data class EditorDownload(
    val filename: String,
    val mime: String,
    val bytes: ByteArray,
)

/**
 * Unified Web MIDI bridge between an Android WebView and either:
 *  - Harbor's emulated FM-1 (`fm1-soc` USB-MIDI via [NativeEngine]), or
 *  - A physical M-VAVE FM-1 connected over USB-C OTG / BLE MIDI (via [MidiHub]).
 *
 * Uses `androidx.webkit` document-start JS injection + `WebMessageListener` scoped strictly to
 * trusted editor origins (`https://editors.harbor.local` and the active editor's origin).
 */
class EditorMidiBridge(
    private val context: Context,
    private val harbor: Harbor,
    private val midi: MidiHub,
    private val onDownload: (EditorDownload) -> Unit,
    private val onPortNameChanged: (String?) -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var replyProxy: JavaScriptReplyProxy? = null
    private var pollJob: Job? = null
    private var target: EditorTarget = EditorTarget.Emulator
    private var lastReportedPortName: String? = null

    /** Attach the JS Web MIDI shim + message listener to [webView] for [allowedOrigin] and local offline origin. */
    fun attach(webView: WebView, allowedOrigin: String) {
        val origins = buildSet {
            add("https://${EditorStore.LOCAL_HOST}")
            originOf(allowedOrigin)?.let { add(it) }
        }
        val shimJs = context.assets.open("editor_midi_shim.js").bufferedReader().use { it.readText() }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(webView, shimJs, origins)
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(webView, "HarborMidi", origins) { _, message, _, isMainFrame, proxy ->
                if (!isMainFrame) return@addWebMessageListener
                replyProxy = proxy
                val text = message.data ?: return@addWebMessageListener
                handleJsMessage(text)
            }
        }
    }

    /** Switch the bridge to [newTarget], re-routing MIDI/SysEx and notifying the editor via `statechange`. */
    fun setTarget(newTarget: EditorTarget) {
        stopActiveSession()
        target = newTarget
        lastReportedPortName = null
        when (newTarget) {
            EditorTarget.Emulator -> {
                harbor.ensureUsbPlugged(true)
                startEmulatorPoll()
            }
            is EditorTarget.Physical -> {
                midi.setEditorDevice(newTarget.deviceId) { msg ->
                    scope.launch {
                        pushMidiToJs(PHYSICAL_PORT_ID, msg)
                    }
                }
                lastReportedPortName = newTarget.name
                onPortNameChanged(newTarget.name)
                pushPortsToJs()
                startPhysicalWatch(newTarget.deviceId)
            }
        }
    }

    /** Send a quick audition Note On/Off to the currently active target (for the mini-keyboard). */
    fun sendAuditionNote(note: Int, down: Boolean, channel: Int = 0) {
        val status = (if (down) 0x90 else 0x80) or (channel and 0x0F)
        val vel = if (down) 100 else 0
        val msg = byteArrayOf(status.toByte(), (note and 0x7F).toByte(), vel.toByte())
        when (val t = target) {
            EditorTarget.Emulator -> NativeEngine.usbMidiSend(msg)
            is EditorTarget.Physical -> midi.sendToDevice(t.deviceId, msg)
        }
    }

    fun close() {
        stopActiveSession()
        replyProxy = null
        scope.cancel()
    }

    private fun stopActiveSession() {
        pollJob?.cancel()
        pollJob = null
        midi.setEditorDevice(null, null)
    }

    private fun startPhysicalWatch(deviceId: Int) {
        pollJob?.cancel()
        pollJob = scope.launch {
            var connected = true
            midi.outTargets.collect { targets ->
                val cur = targets.firstOrNull { it.id == deviceId && it.connected }
                if (cur == null && connected) {
                    connected = false
                    onPortNameChanged(null)
                    pushPortsToJs(physicalConnected = false)
                } else if (cur == null) {
                    // Auto-rebind if a physical FM-1 is replugged under a new Android deviceId.
                    val replacement = midi.preferredPhysicalTarget()
                    if (replacement != null) {
                        setTarget(EditorTarget.Physical(replacement.id, replacement.name))
                    }
                }
            }
        }
    }
    private fun startEmulatorPoll() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive) {
                val prod = NativeEngine.usbProduct()
                if (prod != lastReportedPortName) {
                    lastReportedPortName = prod
                    onPortNameChanged(prod)
                    pushPortsToJs()
                }
                val msgs = NativeEngine.usbMidiPoll()
                if (msgs != null) {
                    for (m in msgs) {
                        pushMidiToJs(EMU_PORT_ID, m)
                    }
                }
                delay(10L)
            }
        }
    }

    private fun handleJsMessage(raw: String) {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (obj.optString("type")) {
            "ready", "request" -> pushPortsToJs()
            "send" -> {
                val b64 = obj.optString("data")
                if (b64.isBlank()) return
                val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: return
                when (val t = target) {
                    EditorTarget.Emulator -> NativeEngine.usbMidiSend(bytes)
                    is EditorTarget.Physical -> midi.sendToDevice(t.deviceId, bytes)
                }
            }
            "download" -> {
                val filename = obj.optString("filename", "fm1-export.bin")
                val mime = obj.optString("mime", "application/octet-stream")
                val b64 = obj.optString("data")
                val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: return
                onDownload(EditorDownload(filename, mime, bytes))
            }
        }
    }

    private fun pushPortsToJs(physicalConnected: Boolean = true) {
        val proxy = replyProxy ?: return
        val arr = JSONArray()
        when (val t = target) {
            EditorTarget.Emulator -> {
                val prod = lastReportedPortName
                if (!prod.isNullOrBlank()) {
                    arr.put(JSONObject().apply {
                        put("id", EMU_PORT_ID)
                        put("name", prod)
                        put("manufacturer", "Harbor (FM-1 Emulator)")
                    })
                }
            }
            is EditorTarget.Physical -> {
                if (physicalConnected && midi.outTargets.value.any { it.id == t.deviceId && it.connected }) {
                    arr.put(JSONObject().apply {
                        put("id", PHYSICAL_PORT_ID)
                        put("name", t.name)
                        put("manufacturer", "M-VAVE")
                    })
                }
            }
        }
        val payload = JSONObject().apply {
            put("type", "ports")
            put("ports", arr)
        }
        runCatching { proxy.postMessage(payload.toString()) }
    }

    private fun pushMidiToJs(portId: String, bytes: ByteArray) {
        val proxy = replyProxy ?: return
        val payload = JSONObject().apply {
            put("type", "midi")
            put("portId", portId)
            put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
        }
        runCatching { proxy.postMessage(payload.toString()) }
    }

    companion object {
        private const val EMU_PORT_ID = "harbor-emu-0"
        private const val PHYSICAL_PORT_ID = "harbor-hw-0"

        fun originOf(url: String): String? = runCatching {
            val u = URI(url)
            if (u.scheme != "http" && u.scheme != "https") return null
            val host = u.host ?: return null
            val defaultPort = if (u.scheme == "https") 443 else 80
            val portSuffix = if (u.port != -1 && u.port != defaultPort) ":${u.port}" else ""
            "${u.scheme}://$host$portSuffix"
        }.getOrNull()
    }
}
