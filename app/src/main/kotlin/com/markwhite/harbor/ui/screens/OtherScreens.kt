package com.markwhite.harbor.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.markwhite.harbor.HarborApp
import com.markwhite.harbor.R
import com.markwhite.harbor.data.FirmwareEntry
import com.markwhite.harbor.data.KeybedMode
import com.markwhite.harbor.data.KnobGesture
import com.markwhite.harbor.data.UsageMode
import com.markwhite.harbor.ui.AudioWaveIcon
import com.markwhite.harbor.ui.DinIcon
import com.markwhite.harbor.ui.Fm1Icon
import com.markwhite.harbor.ui.HybridIcon
import com.markwhite.harbor.ui.KeyboardIcon
import com.markwhite.harbor.ui.PhoneIcon
import com.markwhite.harbor.ui.Screen
import com.markwhite.harbor.ui.StorageIcon
import com.markwhite.harbor.ui.TuneIcon
import com.markwhite.harbor.ui.panel.Finish
import com.markwhite.harbor.ui.panel.Finishes
import com.markwhite.harbor.ui.panel.Fm1Panel
import com.markwhite.harbor.ui.panel.finishOf
import com.markwhite.harbor.ui.panel.knobShade
import com.markwhite.harbor.ui.theme.Tokens

const val DISCLAIMER = "Harbor plays M-VAVE FM-1 firmwares. Not made by or affiliated with M-VAVE. " +
    "Each firmware is its author's, under its own licence; Harbor hosts none of them."

/** Controls & display (ui-spec §6.7). */
@Composable
fun ControlsScreen(app: HarborApp, onBack: () -> Unit) {
    val s = app.settings
    SubScreen("Controls & display", onBack) {
        Section("Knobs") {
            Choice(
                "Gesture",
                listOf(
                    KnobGesture.Vertical to "Up/down",
                    KnobGesture.Horizontal to "Left/right",
                    KnobGesture.Circular to "Circular",
                    KnobGesture.Both to "Both",
                ),
                s.knobGesture.collectAsState().value,
                s::setKnobGesture,
            )
            Choice("Sensitivity", listOf(18f to "Fine", 12f to "Normal", 8f to "Fast"), s.knobDpPerDetent.collectAsState().value, s::setKnobDpPerDetent)
            SwitchRow("Tap a knob to step", s.tapToStep.collectAsState().value, "Top or right half +1, bottom or left −1", s::setTapToStep)
        }
        Section("Keys") {
            Choice("Keybed in phone portrait", listOf(KeybedMode.TwoTiers to "Two tiers", KeybedMode.SingleRow to "Single row"),
                s.keybedMode.collectAsState().value, s::setKeybedMode)
            Choice("Note names on keys", listOf(0 to "Off", 1 to "C only", 2 to "All"), s.noteNames.collectAsState().value, s::setNoteNames)
            SwitchRow(
                "Velocity-sensitive keys",
                s.velocityKeys.collectAsState().value,
                "Top of key = soft, bottom = loud (for velocity-aware firmwares)",
                s::setVelocityKeys,
            )
        }
        Section("Haptics") {
            SwitchRow("Knob detents", s.hapticKnobs.collectAsState().value, onChange = s::setHapticKnobs)
            SwitchRow("Buttons", s.hapticButtons.collectAsState().value, onChange = s::setHapticButtons)
            SwitchRow("Keys", s.hapticKeys.collectAsState().value, onChange = s::setHapticKeys)
        }
        Section("Display") {
            Choice(
                "Portrait layout",
                listOf(0 to "Full", 1 to "No keys", 2 to "Screen", 3 to "Dark"),
                s.portraitPage.collectAsState().value,
                s::setPortraitPage,
            )
            PanelAppearanceControls(s, showPreview = true)
            SwitchRow("Smooth LCD scaling", s.smoothLcd.collectAsState().value, "Off: pixel-exact", s::setSmoothLcd)
            SwitchRow("Immersive in landscape", s.immersive.collectAsState().value, "Hide the status bar while playing", s::setImmersive)
        }
        Section("Accessibility") {
            SwitchRow("Hold assist", s.holdAssist.collectAsState().value, "A tap latches a button down; the next tap releases it", s::setHoldAssist)
            SwitchRow("Flat high-contrast panel", s.flatPanel.collectAsState().value, "Plain keys with strong outlines", s::setFlatPanel)
        }
    }
}

private data class SettingsRowItem(
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val label: String,
    val sub: String,
    val screen: Screen? = null,
    val onClick: (() -> Unit)? = null,
)

@Composable
fun SettingsHub(go: (Screen) -> Unit, onBack: () -> Unit, onReplaySetup: (() -> Unit)? = null) {
    SubScreen("Settings", onBack) {
        val groups = listOf(
            "Instrument & I/O" to listOf(
                SettingsRowItem(DinIcon, "MIDI & Hardware", "Devices, MIDI Out & Dual mode, Clock, FM-1 preset", Screen.Midi),
                SettingsRowItem(AudioWaveIcon, "Audio & Recording", "Output, buffer, clock, Studio recording source & format", Screen.Audio),
            ),
            "Panel & Data" to listOf(
                SettingsRowItem(TuneIcon, "Controls & display", "Knobs, keys, velocity, haptics, panel finish", Screen.Controls),
                SettingsRowItem(StorageIcon, "Storage & offline data", "Firmwares, flash saves, offline editors, recordings, cache", Screen.Storage),
            ),
            "Reference" to buildList {
                if (onReplaySetup != null) {
                    add(SettingsRowItem(HybridIcon, "Setup wizard", "Choose Phone Synth, FM-1 Companion, or Hybrid workflow", onClick = onReplaySetup))
                }
                add(SettingsRowItem(KeyboardIcon, "Help", "Playing, saving, known limits", Screen.Help))
                add(SettingsRowItem(Fm1Icon, "About & licences", "fm1-emu, firmware authors, open source", Screen.About))
            },
        )
        for ((heading, items) in groups) {
            Section(heading) {
                items.forEachIndexed { i, item ->
                    if (i > 0) HorizontalDivider(color = Tokens.line.copy(alpha = 0.6f))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { item.onClick?.invoke() ?: item.screen?.let(go) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Tokens.well),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(item.icon, null, Modifier.size(18.dp), tint = Tokens.amberHi)
                        }
                        Column(Modifier.weight(1f)) {
                            Text(item.label, style = MaterialTheme.typography.titleMedium)
                            Text(item.sub, style = MaterialTheme.typography.bodySmall, color = Tokens.dim)
                        }
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Tokens.dim)
                    }
                }
            }
        }
    }
}

@Composable
fun HelpScreen(onBack: () -> Unit) {
    SubScreen("Help", onBack) {
        Section("Controls") {
            Text("The firmware decides what each button does: Harbor passes every press, release and turn through, exactly as the hardware would.")
            Bullets(
                "Knobs are endless: drag up or down (or around, in settings). Their value is on the firmware's screen.",
                "MASTER is the volume in most firmwares.",
                "Use several fingers: chords, or hold a key and turn a knob.",
                "Slide across the keys for a glissando.",
                "Swipe up from the bottom edge for Android's navigation while playing.",
            )
        }
        Section("Saving") {
            Text("Patches live in the firmware. Use its own SAVE and Harbor keeps everything it writes to flash, per firmware version, automatically.")
        }
        Section("Recording") {
            Text("The red dot at the top records what the firmware plays, MASTER included, at 44.1 kHz stereo (WAV 16/24-bit, AIFF, or M4A in Audio & performance). " +
                "Tap the timer to stop. Recordings go to Music/Harbor and can be played, renamed, compressed, or shared in Library ▸ Recordings.")
            Text("The panel's own REC button belongs to the firmware: it records into the firmware's sequencer, not audio.", color = Tokens.dim)
        }
        Section("Play from a computer (USB)") {
            Text("Plug the phone into the computer, set its USB mode to MIDI (the \"Charging this device via USB\" notification, or Settings ▸ Connected devices ▸ USB), " +
                "then pick the phone as a MIDI output in your DAW. Sound plays from the phone, not over the cable.")
        }
        Section("Known limits") {
            Bullets(
                "No MIDI out: nothing leaves Harbor as MIDI.",
                "USB and Bluetooth features inside firmwares don't work.",
                "No microphone input (sampler firmwares can't record).",
                "M-VAVE's factory patch bank isn't included; load a DX7 bank instead.",
                "Some firmwares ignore plain note-ons.",
                "TalkBack can't read the firmware's screen.",
                "SMK-37 firmwares arrive in a later version.",
            )
        }
    }
}

@Composable
private fun Bullets(vararg lines: String) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (l in lines) Row {
            Text("•", color = Tokens.amber, modifier = Modifier.width(16.dp))
            Text(l)
        }
    }
}

@Composable
fun AboutScreen(app: HarborApp, onBack: () -> Unit) {
    val context = LocalContext.current
    val installed by app.store.installed.collectAsState()
    val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: ""
    SubScreen("About & licences", onBack) {
        InfoCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                androidx.compose.foundation.Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.size(64.dp))
                Column {
                    Text("Harbor", style = MaterialTheme.typography.headlineSmall)
                    Text("Version $version", color = Tokens.dim)
                }
            }
            Text(DISCLAIMER, style = MaterialTheme.typography.bodySmall)
        }
        Section("Emulator") {
            Text("Harbor runs fm1-emu by Joakim Eriksson (MIT): the FM-1's CPU, chip, screen, keys, knobs and audio.")
            LinkButton("github.com/joakimeriksson/fm1-emu", "https://github.com/joakimeriksson/fm1-emu")
            Text(FM1_EMU_LICENSE, style = MaterialTheme.typography.bodySmall, color = Tokens.dim)
        }
        Section("Firmware on this device") {
            if (installed.isEmpty()) Text("None yet. Harbor hosts no firmware; each one downloads from its author.", color = Tokens.dim)
            for (p in installed) {
                val e = app.catalog.byId(p.catalogId)
                Column {
                    Text(p.title, style = MaterialTheme.typography.titleSmall)
                    Text("${e?.author ?: "opened from a file"} · ${e?.license ?: "licence unknown"}", style = MaterialTheme.typography.bodySmall, color = Tokens.dim)
                }
            }
        }
        Section("Privacy") {
            Text(PRIVACY_SUMMARY, style = MaterialTheme.typography.bodySmall)
        }
        Section("Thanks") {
            val ctx = LocalContext.current
            Text(
                "Firmware list: The Firmware Hub – thefirmwarehub.com",
                style = MaterialTheme.typography.bodySmall,
                color = Tokens.amberHi,
                modifier = Modifier.clickable { openUrl(ctx, "https://thefirmwarehub.com") },
            )
            Text(
                "Hub compilation licensed under CC BY 4.0 (merged with fm1-emu's checked list; each firmware's text, picture and licence remain its maker's).",
                style = MaterialTheme.typography.bodySmall,
                color = Tokens.dim,
            )
            Text("To the FM-1 reverse-engineering and firmware community: FM-1-RE, Felucca and its many forks, the FM-1 Firmware Hub, and every firmware's author.",
                style = MaterialTheme.typography.bodySmall)
            Text("Open-source components: AndroidX and Jetpack Compose (Apache-2.0), Kotlin and kotlinx (Apache-2.0), Barlow Condensed (OFL-1.1), " +
                "Rust crates jni, ndk, rtrb, serde, base64, sha2 (MIT/Apache-2.0).",
                style = MaterialTheme.typography.bodySmall, color = Tokens.dim)
        }
    }
}

/** In-app summary of docs/privacy-policy.md: keep the two in step. */
private const val PRIVACY_SUMMARY = "Harbor has no account, ads, analytics or tracking, and sends nothing about you anywhere. " +
    "It fetches the firmware lists from fm1-emu's site and the FM-1 Firmware Hub, the firmwares' screenshots from the Hub, " +
    "and a firmware from where its author publishes it when you choose one; " +
    "those servers see an ordinary web request. Firmwares, their saves and your settings stay on this device unless you export a backup. " +
    "Recordings are saved to the Music/Harbor folder on this device and go nowhere unless you share them. " +
    "Bluetooth is used only to find and play Bluetooth MIDI instruments, when you pair one, never for location. " +
    "\"Copy a report\" puts this device's model and Harbor's diagnostics on your clipboard, and only when you tap it."

private const val FM1_EMU_LICENSE = """MIT License

Copyright (c) 2026 Joakim Eriksson

Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE."""

/** First run (ui-spec §6.1): three steps, no permission prompts, Felucca preselected. */
@Composable
fun Onboarding(app: HarborApp, onDone: () -> Unit) {
    var step by remember { mutableIntStateOf(0) }
    var mode by remember { mutableStateOf(app.settings.usageMode.value) }
    var companionAlsoEmulate by remember { mutableStateOf(false) }
    val catalog by app.catalog.entries.collectAsState()
    val suggestions = remember(catalog) {
        listOf("felucca", "sloop", "x0x", "obervave", "amb")
            .mapNotNull { id -> catalog.firmwares.firstOrNull { it.id == id } }
    }
    var pick by remember(suggestions) { mutableStateOf(suggestions.firstOrNull()) }

    fun finish(applyFirmware: Boolean) {
        app.settings.applyUsageMode(mode)
        onDone()
        val shouldDock = applyFirmware && (mode != UsageMode.Companion || companionAlsoEmulate)
        if (shouldDock) {
            (pick ?: catalog.firmwares.firstOrNull { it.id == catalog.default })?.let { app.harbor.play(it) }
        }
    }

    Box(Modifier.fillMaxSize().background(Tokens.room).safeDrawingPadding(), contentAlignment = Alignment.Center) {
        Column(
            Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Progress dots
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (i in 0..2) {
                    Box(
                        Modifier
                            .height(4.dp)
                            .width(if (i == step) 28.dp else 10.dp)
                            .clip(CircleShape)
                            .background(if (i <= step) Tokens.amber else Tokens.line),
                    )
                }
                Spacer(Modifier.weight(1f))
                Text("${step + 1} / 3", style = MaterialTheme.typography.labelSmall, color = Tokens.dim)
            }

            when (step) {
                0 -> {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        androidx.compose.foundation.Image(
                            painterResource(R.drawable.ic_launcher_foreground),
                            null,
                            Modifier.size(64.dp),
                        )
                        Column {
                            Text("Welcome to Harbor", style = MaterialTheme.typography.headlineMedium)
                            Text("How do you want to use Harbor?", style = MaterialTheme.typography.bodyMedium, color = Tokens.dim)
                        }
                    }

                    val modes = listOf(
                        Triple(
                            UsageMode.Emulator,
                            PhoneIcon,
                            "Play FM-1 firmwares straight on your phone or tablet — no hardware needed.",
                        ),
                        Triple(
                            UsageMode.Companion,
                            Fm1Icon,
                            "Record your physical FM-1 over USB-C, edit patches on your phone, and sync MIDI.",
                        ),
                        Triple(
                            UsageMode.Hybrid,
                            HybridIcon,
                            "Play phone + physical FM-1 together, layer sounds, edit patches, and record aligned stems.",
                        ),
                    )
                    for ((m, icon, desc) in modes) {
                        val selected = mode == m
                        val shape = RoundedCornerShape(16.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .background(if (selected) Tokens.well else Tokens.card)
                                .border(
                                    width = if (selected) 1.5.dp else 1.dp,
                                    color = if (selected) Tokens.amber else Tokens.line.copy(alpha = 0.6f),
                                    shape = shape,
                                )
                                .clickable { mode = m }
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Box(
                                Modifier
                                    .size(48.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (selected) Tokens.amber.copy(alpha = 0.18f) else Tokens.room),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(icon, null, Modifier.size(26.dp), tint = if (selected) Tokens.amberHi else Tokens.dim)
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    m.label,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = if (selected) Tokens.amberHi else Tokens.ink,
                                )
                                Text(desc, style = MaterialTheme.typography.bodySmall, color = Tokens.dim)
                            }
                        }
                    }
                    Text(
                        "You can switch modes anytime from Settings. Not made by or affiliated with M-VAVE.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Tokens.faint,
                    )
                }

                1 -> {
                    if (mode == UsageMode.Companion && !companionAlsoEmulate) {
                        Text("Ready for your FM-1", style = MaterialTheme.typography.headlineSmall)
                        Text(
                            "Plug your physical M-VAVE FM-1 into your phone with a USB-C data cable to unlock:",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Tokens.dim,
                        )
                        val highlights = listOf(
                            Triple(AudioWaveIcon, "Direct USB audio recording", "Captures clean native 44.1 kHz stereo audio from h1, SLOOP, Felucca, and more."),
                            Triple(TuneIcon, "In-app sound editors", "Tweak synth patches, sequences, and samples straight from your phone — even offline."),
                            Triple(DinIcon, "MIDI clock & routing", "Drive your FM-1 from Harbor's touch keybed or sync tempo over USB/Bluetooth MIDI."),
                        )
                        for ((icon, title, sub) in highlights) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Tokens.card)
                                    .border(1.dp, Tokens.line.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
                                    .padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Box(
                                    Modifier.size(38.dp).clip(RoundedCornerShape(10.dp)).background(Tokens.well),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(icon, null, Modifier.size(20.dp), tint = Tokens.green)
                                }
                                Column(Modifier.weight(1f)) {
                                    Text(title, style = MaterialTheme.typography.titleSmall)
                                    Text(sub, style = MaterialTheme.typography.bodySmall, color = Tokens.dim)
                                }
                            }
                        }
                        TextButton(onClick = { companionAlsoEmulate = true }) {
                            Text("Also pick a firmware to try in the emulator →", color = Tokens.amberHi)
                        }
                    } else {
                        Text("Pick a firmware to start", style = MaterialTheme.typography.headlineSmall)
                        Text(
                            "Harbor downloads firmwares directly from their authors. You can browse all ${catalog.firmwares.size} anytime from Library.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Tokens.dim,
                        )
                        for (e in suggestions) {
                            val selected = pick == e
                            val shape = RoundedCornerShape(14.dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(shape)
                                    .background(if (selected) Tokens.well else Tokens.card)
                                    .border(
                                        width = if (selected) 1.5.dp else 1.dp,
                                        color = if (selected) Tokens.amber else Tokens.line.copy(alpha = 0.5f),
                                        shape = shape,
                                    )
                                    .clickable { pick = e }
                                    .padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Box(
                                    Modifier
                                        .size(64.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Tokens.room),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        e.name.take(2).uppercase(),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = Tokens.dim,
                                    )
                                    FirmwareImage(app, e.cardImage, e.name, 64.dp)
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            e.name,
                                            style = MaterialTheme.typography.titleSmall,
                                            color = if (selected) Tokens.amberHi else Tokens.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (!e.editor.isNullOrBlank()) {
                                            Text(
                                                "Editor",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = Tokens.green,
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .background(Tokens.green.copy(alpha = 0.14f))
                                                    .padding(horizontal = 5.dp, vertical = 1.dp),
                                            )
                                        }
                                    }
                                    Text(
                                        e.about,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Tokens.dim,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                else -> {
                    Text("Quick tips", style = MaterialTheme.typography.headlineSmall)
                    val tips = when (mode) {
                        UsageMode.Companion -> listOf(
                            Triple(Fm1Icon, "Look for the green FM-1 icon", "When your FM-1 is plugged in, tap the green FM-1 icon in the top bar for Studio Recording, MIDI Clock, and routing."),
                            Triple(TuneIcon, "Edit sounds without a PC", "Open Sound editor from ⋮ or MIDI & Hardware, and tap the download icon to keep it offline."),
                            Triple(AudioWaveIcon, "Record straight to Music/Harbor", "Tap the red dot in the header (or long-press it to switch between Emulated, FM-1 HW, and Both)."),
                        )
                        UsageMode.Hybrid -> listOf(
                            Triple(HybridIcon, "Layer phone + FM-1 together", "Tap the green FM-1 icon to switch keybed routing (Dual/Layered) and record aligned stems + a stereo Mix."),
                            Triple(KeyboardIcon, "Multi-touch knobs & keys", "Drag knobs up or down, hold chords, or hold a key while turning a knob."),
                            Triple(TuneIcon, "Sound editors for both", "Open Sound editor from ⋮ and switch between Emulator and Physical FM-1 in the top bar."),
                        )
                        UsageMode.Emulator -> listOf(
                            Triple(KeyboardIcon, "Multi-touch knobs & keys", "Drag knobs up or down. Use several fingers for chords, or hold a key while turning a knob."),
                            Triple(StorageIcon, "Saves stay with the firmware", "Press the firmware's SAVE button and Harbor automatically keeps its flash patches."),
                            Triple(TuneIcon, "In-app sound editors", "For firmwares with a web editor (like Felucca or SLOOP), open Sound editor from ⋮ — and save it offline."),
                        )
                    }
                    for ((icon, title, body) in tips) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Tokens.card)
                                .border(1.dp, Tokens.line.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(
                                Modifier.size(38.dp).clip(RoundedCornerShape(10.dp)).background(Tokens.well),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(icon, null, Modifier.size(20.dp), tint = Tokens.amberHi)
                            }
                            Column(Modifier.weight(1f)) {
                                Text(title, style = MaterialTheme.typography.titleSmall)
                                Text(body, style = MaterialTheme.typography.bodySmall, color = Tokens.dim)
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (step > 0) {
                    TextButton(onClick = { step-- }) { Text("Back") }
                } else {
                    TextButton(onClick = { finish(true) }) { Text("Skip") }
                }
                Spacer(Modifier.weight(1f))
                if (step < 2) {
                    Button(onClick = { step++ }) { Text("Next") }
                } else {
                    Button(onClick = { finish(true) }) {
                        Text(if (mode == UsageMode.Companion && !companionAlsoEmulate) "Open Harbor" else "Start playing")
                    }
                }
            }
        }
    }
}
