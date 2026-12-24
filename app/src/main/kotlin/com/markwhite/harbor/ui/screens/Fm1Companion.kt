package com.markwhite.harbor.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.markwhite.harbor.HarborApp
import com.markwhite.harbor.data.MidiOutMode
import com.markwhite.harbor.data.RecordSource
import com.markwhite.harbor.engine.HarborEvent
import com.markwhite.harbor.ui.recordTimeMs
import com.markwhite.harbor.ui.theme.Eyebrow
import com.markwhite.harbor.ui.theme.Mono
import com.markwhite.harbor.ui.theme.Tokens
import kotlin.math.roundToInt

/**
 * Compact pill shown in the Play header and Library when a physical M-VAVE FM-1 is detected
 * over USB-C OTG or BLE MIDI.
 */
@Composable
fun Fm1ConnectedPill(
    deviceName: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.clip(RoundedCornerShape(999.dp)).clickable(onClick = onClick),
        shape = RoundedCornerShape(999.dp),
        color = Tokens.green.copy(alpha = 0.16f),
        border = BorderStroke(1.dp, Tokens.green.copy(alpha = 0.55f)),
    ) {
        Row(
            Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            androidx.compose.material3.Icon(com.markwhite.harbor.ui.Fm1Icon, null, Modifier.size(15.dp), tint = Tokens.green)
            Text(
                "FM-1",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                color = Tokens.green,
                maxLines = 1,
            )
        }
    }
}

/**
 * Unified Studio & FM-1 live control sheet:
 * - Direct in-place Recording (Emulated, Hardware USB/line-in, or simultaneous Studio Session + Mix)
 * - Auto-sync MIDI Clock with Record
 * - Keybed MIDI Out & Dual/Layered mode
 * - 24 PPQN MIDI Clock & Transport
 */
@Composable
fun Fm1CompanionSheetContent(
    app: HarborApp,
    onOpenRecordings: () -> Unit,
    onOpenMidi: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val fm1Name by app.midi.fm1Connected.collectAsState()
    val outTargets by app.midi.outTargets.collectAsState()
    val outMode by app.settings.midiOutMode.collectAsState()
    val outCh by app.settings.midiOutChannel.collectAsState()
    val clockRunning by app.midi.clockRunning.collectAsState()
    val bpm by app.settings.midiClockBpm.collectAsState()
    val recSource by app.settings.recordSource.collectAsState()
    val autoSyncClock by app.settings.autoSyncClockOnRecord.collectAsState()
    val usbGapRepair by app.settings.usbGapRepair.collectAsState()
    val studioState by app.studio.state.collectAsState()
    var showUsbDetails by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val probedDiag = androidx.compose.runtime.remember(studioState.active, studioState.hwDiagnostics, fm1Name) {
        studioState.hwDiagnostics.ifBlank { app.studio.hardware.probeInputDiagnostics() }
    }
    val harborRec by app.harbor.recording.collectAsState()
    val docked by app.harbor.docked.collectAsState()

    val isRecording = studioState.active || harborRec != null

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            app.studio.start(app.settings.recordSource.value)
        } else {
            app.harbor.emitEvent(HarborEvent.Message("Audio input permission is needed to record external hardware."))
        }
    }

    fun startRecordingNow() {
        val src = app.settings.recordSource.value
        if (app.studio.needsAudioPermission(src) &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            permLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            app.studio.start(src)
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Studio & FM-1", style = MaterialTheme.typography.titleMedium)
                Text(
                    fm1Name?.let { "Connected: $it" }
                        ?: if (outTargets.isNotEmpty()) "${outTargets.size} MIDI output${if (outTargets.size == 1) "" else "s"} ready"
                        else "Connect an FM-1 over USB-C OTG or BLE MIDI",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (fm1Name != null) Tokens.green else Tokens.dim,
                )
            }
            TextButton(onClick = onClose) { Text("Done") }
        }

        // 1. Live Recording & Studio Session (right here on Play — no detour to Library)
        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = Tokens.well),
            border = BorderStroke(1.dp, if (isRecording) Tokens.rec.copy(alpha = 0.7f) else Tokens.line.copy(alpha = 0.6f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("RECORDING & STUDIO SESSION", style = Eyebrow, color = if (isRecording) Tokens.rec else Tokens.amberHi)
                Choice(
                    "Source",
                    listOf(
                        RecordSource.Emulated to "Emulated",
                        RecordSource.Hardware to "FM-1 HW",
                        RecordSource.StudioBoth to "Both (Mix)",
                    ),
                    recSource,
                ) { if (!isRecording) app.settings.setRecordSource(it) }
                Text(
                    when (recSource) {
                        RecordSource.Emulated -> "Captures Harbor's emulated FM-1 audio."
                        RecordSource.Hardware -> "Captures physical FM-1 audio via ${studioState.hwInputLabel}."
                        RecordSource.StudioBoth -> "Records Harbor + physical FM-1 simultaneously, saving a soft-limited stereo Mix plus both aligned stems."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = Tokens.dim,
                )
                if (studioState.mixing) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("Mixing Harbor + FM-1 stems…", style = MaterialTheme.typography.bodySmall, color = Tokens.amberHi)
                } else if (isRecording && (studioState.source == RecordSource.Hardware || studioState.source == RecordSource.StudioBoth)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(recordTimeMs(studioState.elapsedMs), style = Mono, color = Tokens.rec)
                        LinearProgressIndicator(
                            progress = { studioState.hwPeak.coerceIn(0f, 1f) },
                            modifier = Modifier.weight(1f).height(6.dp).clip(CircleShape),
                            color = Tokens.amber,
                            trackColor = Tokens.line,
                        )
                    }
                }
                studioState.error?.let { err ->
                    Text(err, style = MaterialTheme.typography.bodySmall, color = Tokens.error)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    if (isRecording) {
                        Button(
                            onClick = { app.studio.stop() },
                            colors = ButtonDefaults.buttonColors(containerColor = Tokens.rec),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Stop Recording")
                        }
                    } else {
                        val canStart = recSource == RecordSource.Hardware || docked != null
                        FilledTonalButton(
                            onClick = ::startRecordingNow,
                            enabled = canStart && !studioState.mixing,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                when (recSource) {
                                    RecordSource.Emulated -> "Record Emulated"
                                    RecordSource.Hardware -> "Record Physical FM-1"
                                    RecordSource.StudioBoth -> "Start Studio Session"
                                },
                            )
                        }
                    }
                }
                SwitchRow(
                    "Auto-sync MIDI Clock with Record",
                    autoSyncClock,
                    "Starts & stops 24 PPQN Clock + Transport automatically when recording",
                    app.settings::setAutoSyncClockOnRecord,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { showUsbDetails = !showUsbDetails }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (showUsbDetails) "USB audio details ▴" else "USB audio details ▾",
                        style = MaterialTheme.typography.labelMedium,
                        color = Tokens.dim,
                        modifier = Modifier.weight(1f),
                    )
                    if (!showUsbDetails && studioState.active) {
                        Text(
                            studioState.hwInputLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = Tokens.amberHi,
                            maxLines = 1,
                        )
                    }
                }
                if (showUsbDetails) {
                    Text(
                        probedDiag,
                        style = Mono,
                        color = Tokens.dim,
                    )
                    SwitchRow(
                        "USB zero-gap repair (AudioRecord fallback)",
                        usbGapRepair,
                        "Splices short zero-pad bursts when direct UAC1 is unavailable",
                        app.settings::setUsbGapRepair,
                    )
                }
            }
        }

        // 1b. Live FM-1 Audio Thru & Stereo FX Bus
        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = Tokens.card),
            border = BorderStroke(1.dp, if (studioState.thruActive) Tokens.green.copy(alpha = 0.55f) else Tokens.line.copy(alpha = 0.55f)),
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("FM-1 LIVE AUDIO THRU & FX", style = Eyebrow, color = if (studioState.thruActive) Tokens.green else Tokens.amberHi)
                SwitchRow(
                    "Hear FM-1 through phone audio",
                    studioState.thruActive,
                    "Routes physical FM-1 USB audio live into Harbor's output + Stereo FX bus",
                    app.studio::setThruEnabled,
                )
                if (studioState.thruActive) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Input Gain: ${(studioState.thruGain * 100).roundToInt()}%", style = MaterialTheme.typography.labelSmall, color = Tokens.dim)
                        Slider(
                            value = studioState.thruGain,
                            onValueChange = { app.studio.setThruFx(gain = it) },
                            valueRange = 0f..1.8f,
                        )
                        Text("Tape Drive: ${(studioState.thruDrive * 100).roundToInt()}%", style = MaterialTheme.typography.labelSmall, color = Tokens.dim)
                        Slider(
                            value = studioState.thruDrive,
                            onValueChange = { app.studio.setThruFx(drive = it) },
                            valueRange = 0f..1f,
                        )
                        Text("Ping-Pong Delay: ${(studioState.thruDelay * 100).roundToInt()}%", style = MaterialTheme.typography.labelSmall, color = Tokens.dim)
                        Slider(
                            value = studioState.thruDelay,
                            onValueChange = { app.studio.setThruFx(delay = it) },
                            valueRange = 0f..0.7f,
                        )
                    }
                }
            }
        }

        // 2. Keybed MIDI Out & Dual Mode
        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = Tokens.well),
            border = BorderStroke(1.dp, Tokens.line.copy(alpha = 0.6f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("KEYBED MIDI OUT & DUAL MODE", style = Eyebrow, color = Tokens.amberHi)
                Choice(
                    "Routing",
                    MidiOutMode.entries.map { it to it.shortLabel },
                    outMode,
                    app.settings::setMidiOutMode,
                )
                Text(
                    when (outMode) {
                        MidiOutMode.EmulatedOnly -> "Touch keybed plays Harbor's emulated FM-1; incoming MIDI plays Harbor."
                        MidiOutMode.DualLayered -> "Touch keybed drives both Harbor and your physical FM-1 together."
                        MidiOutMode.HardwareOnly -> "Touch keybed drives only your physical FM-1 over MIDI Out."
                        MidiOutMode.Independent -> "Isolated: no MIDI notes sent or received between devices — play & record both independently (Clock still syncs)."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = Tokens.dim,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Output channel", style = MaterialTheme.typography.bodySmall, color = Tokens.dim, modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = { app.settings.setMidiOutChannel((outCh - 1).coerceAtLeast(0)) }) { Text("−") }
                    Text("Ch ${outCh + 1}", style = Mono, color = Tokens.amberHi)
                    OutlinedButton(onClick = { app.settings.setMidiOutChannel((outCh + 1).coerceAtMost(15)) }) { Text("+") }
                }
            }
        }

        // 3. MIDI Clock & Transport
        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = Tokens.well),
            border = BorderStroke(1.dp, Tokens.line.copy(alpha = 0.6f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("MIDI CLOCK & TRANSPORT", style = Eyebrow, color = Tokens.amberHi)
                        Text("24 PPQN sync to physical FM-1 & Harbor", style = MaterialTheme.typography.bodySmall, color = Tokens.dim)
                    }
                    Text("$bpm BPM", style = Mono, color = Tokens.ink)
                }
                Slider(
                    value = bpm.toFloat(),
                    onValueChange = { app.midi.setClockBpm(it.roundToInt()) },
                    valueRange = 40f..240f,
                    colors = SliderDefaults.colors(
                        thumbColor = Tokens.amberHi,
                        activeTrackColor = Tokens.amber,
                    ),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (clockRunning) {
                        Button(onClick = { app.midi.stopClock() }, modifier = Modifier.weight(1f)) {
                            Text("Stop Clock")
                        }
                    } else {
                        FilledTonalButton(onClick = { app.midi.startClock(bpm) }, modifier = Modifier.weight(1f)) {
                            Text("Start Clock & Sync")
                        }
                    }
                    OutlinedButton(onClick = { app.midi.panic() }) { Text("Panic") }
                }
            }
        }

        HorizontalDivider(color = Tokens.line.copy(alpha = 0.5f))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(onClick = { onClose(); onOpenRecordings() }, modifier = Modifier.weight(1f)) {
                Text("Recordings")
            }
            OutlinedButton(onClick = { onClose(); onOpenMidi() }, modifier = Modifier.weight(1f)) {
                Text("MIDI & Hardware")
            }
        }
    }
}
