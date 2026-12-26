package com.markwhite.harbor.ui.screens

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.net.Uri
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader
import com.markwhite.harbor.HarborApp
import com.markwhite.harbor.data.EditorStore
import com.markwhite.harbor.data.FirmwareNotes
import com.markwhite.harbor.data.isOnline
import com.markwhite.harbor.ui.KeyboardIcon
import com.markwhite.harbor.ui.OfflineDoneIcon
import com.markwhite.harbor.ui.SaveOfflineIcon
import com.markwhite.harbor.ui.editor.EditorDownload
import com.markwhite.harbor.ui.editor.EditorMidiBridge
import com.markwhite.harbor.ui.editor.EditorTarget
import com.markwhite.harbor.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL

/** Launch parameters for [EditorScreen]. */
data class EditorRequest(
    val id: String,
    val name: String,
    val url: String,
    val preferPhysical: Boolean = false,
)

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun EditorScreen(
    app: HarborApp,
    request: EditorRequest,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val docked by app.harbor.docked.collectAsState()
    val outTargets by app.midi.outTargets.collectAsState()
    val savedEditors by app.editors.saved.collectAsState()
    val mirroringMap by app.editors.mirroring.collectAsState()

    val savedMeta = remember(savedEditors, request.id) { savedEditors.firstOrNull { it.id == request.id } }
    val mirrorProgress = mirroringMap[request.id]
    val physicalTarget = remember(outTargets) {
        outTargets.firstOrNull { it.isFm1 && it.connected } ?: outTargets.firstOrNull { it.connected }
    }

    var target by remember {
        val initial = if (request.preferPhysical && physicalTarget != null) {
            EditorTarget.Physical(physicalTarget.id, physicalTarget.name)
        } else if (docked == null && physicalTarget != null) {
            EditorTarget.Physical(physicalTarget.id, physicalTarget.name)
        } else {
            EditorTarget.Emulator
        }
        mutableStateOf<EditorTarget>(initial)
    }
    var connectedPortName by remember { mutableStateOf<String?>(null) }
    var showMiniKeys by remember { mutableStateOf(false) }
    var statusToast by remember { mutableStateOf<String?>(null) }
    var pendingInstallerUrl by remember { mutableStateOf<String?>(null) }
    var pendingDownload by remember { mutableStateOf<EditorDownload?>(null) }
    var pendingFileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    var pendingMicRequest by remember { mutableStateOf<PermissionRequest?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    val online = remember { isOnline(context) }
    var servingOffline by remember(savedMeta) { mutableStateOf(!online && savedMeta != null) }

    val openFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        pendingFileCallback?.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
        pendingFileCallback = null
    }

    val saveFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val dl = pendingDownload
        pendingDownload = null
        if (uri != null && dl != null) {
            scope.launch(Dispatchers.IO) {
                val ok = runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { it.write(dl.bytes) }
                }.isSuccess
                withContext(Dispatchers.Main) {
                    statusToast = if (ok) "Saved ${dl.filename}" else "Could not save ${dl.filename}"
                }
            }
        }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val req = pendingMicRequest
        pendingMicRequest = null
        if (req != null) {
            if (granted) req.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
            else req.deny()
        }
    }

    val bridge = remember(request.id) {
        EditorMidiBridge(
            context = context,
            harbor = app.harbor,
            midi = app.midi,
            onDownload = { dl ->
                pendingDownload = dl
                saveFileLauncher.launch(dl.filename)
            },
            onPortNameChanged = { connectedPortName = it },
        )
    }

    LaunchedEffect(target) {
        bridge.setTarget(target)
    }

    var closing by remember { mutableStateOf(false) }
    val closeCleanly: () -> Unit = {
        if (!closing) {
            closing = true
            scope.launch {
                if (target is EditorTarget.Emulator) {
                    withContext(Dispatchers.IO) { app.harbor.flushSave() }
                }
                onClose()
            }
        }
    }

    BackHandler {
        val wv = webViewRef
        if (wv != null && wv.canGoBack()) wv.goBack() else closeCleanly()
    }

    DisposableEffect(bridge) {
        onDispose {
            bridge.close()
            pendingFileCallback?.onReceiveValue(null)
            pendingFileCallback = null
            pendingMicRequest?.deny()
            pendingMicRequest = null
            webViewRef?.destroy()
            webViewRef = null
        }
    }

    val assetLoader = remember(request.id) {
        WebViewAssetLoader.Builder()
            .setDomain(EditorStore.LOCAL_HOST)
            .addPathHandler("/") { path ->
                val f = app.editors.resolveFile(request.id, path) ?: return@addPathHandler null
                runCatching {
                    WebResourceResponse(
                        EditorStore.guessMimeType(f.name),
                        "utf-8",
                        FileInputStream(f),
                    )
                }.getOrNull()
            }
            .build()
    }

    val initialUrl = remember(request.url, servingOffline, savedMeta) {
        if (servingOffline && savedMeta != null) app.editors.localEntryUrl(savedMeta) else request.url
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Tokens.room),
    ) {
        // Compact Harbor editor top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Tokens.bar)
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconButton(onClick = closeCleanly, modifier = Modifier.size(36.dp)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Close editor", tint = Tokens.ink)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    request.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = Tokens.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val sub = buildString {
                    append(if (target is EditorTarget.Emulator) "Emulator" else "Physical FM-1")
                    val p = connectedPortName
                    if (!p.isNullOrBlank()) append(" · $p")
                    else if (target is EditorTarget.Emulator) append(" · Waiting for USB…")
                    if (servingOffline) append(" · Offline")
                }
                Text(
                    sub,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (connectedPortName != null) Tokens.green else Tokens.dim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // Target toggle pill: Emu | HW
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(Tokens.room)
                    .border(1.dp, Tokens.line, RoundedCornerShape(8.dp))
                    .padding(2.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                TargetPill(
                    label = "Emu",
                    selected = target is EditorTarget.Emulator,
                    enabled = docked != null,
                    onClick = { target = EditorTarget.Emulator },
                )
                TargetPill(
                    label = "FM-1",
                    selected = target is EditorTarget.Physical,
                    enabled = physicalTarget != null,
                    onClick = {
                        val hw = physicalTarget
                        if (hw != null) target = EditorTarget.Physical(hw.id, hw.name)
                        else statusToast = "Connect a physical FM-1 over USB-C OTG or Bluetooth MIDI first."
                    },
                )
            }

            // Save offline / Refresh icon button
            if (mirrorProgress != null) {
                Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Tokens.amber)
                }
            } else {
                IconButton(
                    onClick = {
                        if (!isOnline(context)) {
                            statusToast = "No internet connection to download or refresh this editor."
                            return@IconButton
                        }
                        scope.launch {
                            val res = runCatching {
                                app.editors.saveOffline(request.id, request.name, request.url)
                            }
                            res.onSuccess { meta ->
                                statusToast = "Saved ${request.name} offline (${meta.fileCount} files)."
                                if (servingOffline) {
                                    webViewRef?.loadUrl(app.editors.localEntryUrl(meta))
                                }
                            }.onFailure { err ->
                                statusToast = "Offline save failed: ${err.message}"
                            }
                        }
                    },
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(
                        imageVector = if (savedMeta != null) OfflineDoneIcon else SaveOfflineIcon,
                        contentDescription = if (savedMeta != null) "Refresh offline editor" else "Save editor offline",
                        modifier = Modifier.size(19.dp),
                        tint = if (savedMeta != null) Tokens.amberHi else Tokens.dim,
                    )
                }
            }

            // Collapsible audition mini-keyboard icon toggle
            IconButton(
                onClick = { showMiniKeys = !showMiniKeys },
                modifier = Modifier.size(34.dp),
            ) {
                Icon(
                    imageVector = KeyboardIcon,
                    contentDescription = if (showMiniKeys) "Hide audition keys" else "Show audition keys",
                    modifier = Modifier.size(19.dp),
                    tint = if (showMiniKeys) Tokens.amberHi else Tokens.dim,
                )
            }

            IconButton(
                onClick = { webViewRef?.reload() },
                modifier = Modifier.size(34.dp),
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = "Reload editor", tint = Tokens.dim)
            }
        }

        statusToast?.let { msg ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Tokens.amber.copy(alpha = 0.16f))
                    .clickable { statusToast = null }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(msg, style = MaterialTheme.typography.bodySmall, color = Tokens.ink, modifier = Modifier.weight(1f))
                Text("Dismiss", style = MaterialTheme.typography.labelSmall, color = Tokens.amberHi)
            }
        }

        HorizontalDivider(color = Tokens.line)

        // Editor WebView
        if (!online && savedMeta == null) {
            Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Editor not saved offline", style = MaterialTheme.typography.titleMedium, color = Tokens.ink)
                    Text(
                        "Connect to the internet once and tap Save to keep ${request.name}'s editor on this device for offline use.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Tokens.dim,
                    )
                }
            }
        } else {
            AndroidView(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        webViewRef = this
                        setBackgroundColor(0xFF141518.toInt())
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            useWideViewPort = true
                            loadWithOverviewMode = true
                            builtInZoomControls = true
                            displayZoomControls = false
                            mediaPlaybackRequiresUserGesture = false
                            cacheMode = if (servingOffline) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
                        }
                        bridge.attach(this, request.url)
                        val editorOrigin = EditorMidiBridge.originOf(request.url)

                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
                                val u = req.url
                                if (u.host == EditorStore.LOCAL_HOST) {
                                    return assetLoader.shouldInterceptRequest(u)
                                }
                                // When online and this editor is already mirrored, transparently capture
                                // any dynamically fetched same-origin assets into the offline mirror.
                                if (!servingOffline && req.method == "GET" && editorOrigin != null &&
                                    "${u.scheme}://${u.authority}" == editorOrigin && app.editors.isSaved(request.id)
                                ) {
                                    val path = u.path ?: return null
                                    val captured = runCatching {
                                        val conn = URL(u.toString()).openConnection() as HttpURLConnection
                                        conn.connectTimeout = 8_000
                                        conn.readTimeout = 10_000
                                        if (conn.responseCode in 200..299) {
                                            val mime = conn.contentType?.substringBefore(';') ?: EditorStore.guessMimeType(path)
                                            val data = conn.inputStream.use { it.readBytes() }
                                            app.editors.captureRuntimeAsset(request.id, path, data)
                                            WebResourceResponse(mime, "utf-8", ByteArrayInputStream(data))
                                        } else null
                                    }.getOrNull()
                                    if (captured != null) return captured
                                }
                                return super.shouldInterceptRequest(view, req)
                            }

                            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                                val dest = req.url.toString()
                                if (target is EditorTarget.Physical && EditorStore.isInstallerUrl(dest)) {
                                    pendingInstallerUrl = dest
                                    return true
                                }
                                return false
                            }
                        }

                        webChromeClient = object : WebChromeClient() {
                            override fun onShowFileChooser(
                                webView: WebView,
                                filePathCallback: ValueCallback<Array<Uri>>,
                                fileChooserParams: FileChooserParams,
                            ): Boolean {
                                pendingFileCallback?.onReceiveValue(null)
                                pendingFileCallback = filePathCallback
                                openFileLauncher.launch(arrayOf("*/*"))
                                return true
                            }

                            override fun onPermissionRequest(permReq: PermissionRequest) {
                                val wantsAudio = permReq.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                                if (!wantsAudio) {
                                    permReq.deny()
                                    return
                                }
                                val hasMic = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
                                    PackageManager.PERMISSION_GRANTED
                                if (hasMic) {
                                    permReq.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                                } else {
                                    pendingMicRequest = permReq
                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            }
                        }

                        loadUrl(initialUrl)
                    }
                },
            )
        }

        // Collapsible 1-octave audition mini-keyboard (C4..C5)
        if (showMiniKeys) {
            HorizontalDivider(color = Tokens.line)
            val channel = if (target is EditorTarget.Physical) {
                app.settings.midiOutChannel.value and 0x0F
            } else {
                docked?.entry?.id?.let { FirmwareNotes.preferredChannel(it) } ?: 0
            }
            AuditionMiniKeyboard(
                onNote = { note, down -> bridge.sendAuditionNote(note, down, channel) },
            )
        }
    }

    // Physical FM-1 firmware installer/flasher navigation guard
    pendingInstallerUrl?.let { dest ->
        AlertDialog(
            onDismissRequest = { pendingInstallerUrl = null },
            title = { Text("Firmware installer page") },
            text = {
                Text(
                    "This link leads to a firmware installer or flasher ($dest) while connected to your physical FM-1. " +
                        "Only continue if you intend to flash firmware to the device.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val u = dest
                    pendingInstallerUrl = null
                    webViewRef?.loadUrl(u)
                }) { Text("Continue anyway", color = Tokens.amberHi) }
            },
            dismissButton = {
                TextButton(onClick = { pendingInstallerUrl = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun TargetPill(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (selected) Tokens.amber else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = when {
                selected -> Color(0xFF141518)
                enabled -> Tokens.ink
                else -> Tokens.dim.copy(alpha = 0.5f)
            },
        )
    }
}

/** Compact 1-octave touch strip (C4..C5) to audition sound edits without leaving the editor. */
@Composable
private fun AuditionMiniKeyboard(onNote: (Int, Boolean) -> Unit) {
    val notes = listOf(
        60 to "C4", 61 to "C#", 62 to "D", 63 to "D#", 64 to "E", 65 to "F",
        66 to "F#", 67 to "G", 68 to "G#", 69 to "A", 70 to "A#", 71 to "B", 72 to "C5",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(58.dp)
            .background(Color(0xFF101114))
            .padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        for ((midi, label) in notes) {
            val sharp = label.contains("#")
            var down by remember(midi) { mutableStateOf(false) }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(4.dp))
                    .background(
                        when {
                            down -> Tokens.amber
                            sharp -> Color(0xFF262830)
                            else -> Color(0xFFEAE5D9)
                        },
                    )
                    .pointerInput(midi) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            down = true
                            onNote(midi, true)
                            waitForUpOrCancellation()
                            down = false
                            onNote(midi, false)
                        }
                    },
                contentAlignment = Alignment.BottomCenter,
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (down || !sharp) Color(0xFF18191D) else Color(0xFFD6D8DE),
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }
        }
    }
}
