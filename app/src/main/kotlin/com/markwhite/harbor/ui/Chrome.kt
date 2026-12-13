package com.markwhite.harbor.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.markwhite.harbor.engine.EngineStatus
import com.markwhite.harbor.engine.SaveState
import com.markwhite.harbor.ui.theme.Tokens
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import java.text.DateFormat
import java.util.Date

/** The MIDI 5-pin DIN glyph (ui-spec §9.4). */
val DinIcon: ImageVector by lazy {
    ImageVector.Builder("din", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 2f, fill = null) {
            moveTo(12f, 3f); arcToRelative(9f, 9f, 0f, true, true, -0.01f, 0f); close()
        }
        for ((x, y) in listOf(6.5f to 12f, 17.5f to 12f, 8f to 8f, 16f to 8f, 12f to 6.5f)) {
            path(fill = SolidColor(Color.Black)) {
                moveTo(x - 1.4f, y); arcToRelative(1.4f, 1.4f, 0f, true, true, 2.8f, 0f); arcToRelative(1.4f, 1.4f, 0f, true, true, -2.8f, 0f); close()
            }
        }
        path(fill = SolidColor(Color.Black)) { moveTo(10.5f, 16f); lineTo(13.5f, 16f); lineTo(13.5f, 18f); lineTo(10.5f, 18f); close() }
    }.build()
}

/** Pocket M-VAVE FM-1 hardware silhouette: case, small OLED screen, 4 knobs, and mini keys. */
val Fm1Icon: ImageVector by lazy {
    ImageVector.Builder("fm1", 24.dp, 24.dp, 24f, 24f).apply {
        // Case outline
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f, fill = null) {
            moveTo(3.5f, 5f); lineTo(20.5f, 5f)
            quadTo(22f, 5f, 22f, 6.5f); lineTo(22f, 17.5f)
            quadTo(22f, 19f, 20.5f, 19f); lineTo(3.5f, 19f)
            quadTo(2f, 19f, 2f, 17.5f); lineTo(2f, 6.5f)
            quadTo(2f, 5f, 3.5f, 5f); close()
        }
        // Small OLED screen (top-left)
        path(fill = SolidColor(Color.Black)) {
            moveTo(4.2f, 7.2f); lineTo(9.4f, 7.2f); lineTo(9.4f, 11.4f); lineTo(4.2f, 11.4f); close()
        }
        // 4 rotary knobs (top-right)
        for (x in listOf(11.6f, 14.3f, 17.0f, 19.7f)) {
            path(fill = SolidColor(Color.Black)) {
                moveTo(x - 1.0f, 9.2f); arcToRelative(1.0f, 1.0f, 0f, true, true, 2.0f, 0f)
                arcToRelative(1.0f, 1.0f, 0f, true, true, -2.0f, 0f); close()
            }
        }
        // Mini keybed strip along bottom
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.2f, fill = null) {
            moveTo(4f, 13.8f); lineTo(20f, 13.8f)
            for (x in listOf(6.6f, 9.3f, 12.0f, 14.7f, 17.4f)) {
                moveTo(x, 13.8f); lineTo(x, 17.6f)
            }
        }
    }.build()
}

/** Smartphone silhouette (Onboarding: Phone Synth mode). */
val PhoneIcon: ImageVector by lazy {
    ImageVector.Builder("phone", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f, fill = null) {
            moveTo(7.5f, 2.5f); lineTo(16.5f, 2.5f)
            quadTo(18f, 2.5f, 18f, 4f); lineTo(18f, 20f)
            quadTo(18f, 21.5f, 16.5f, 21.5f); lineTo(7.5f, 21.5f)
            quadTo(6f, 21.5f, 6f, 20f); lineTo(6f, 4f)
            quadTo(6f, 2.5f, 7.5f, 2.5f); close()
        }
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.4f, fill = null) {
            moveTo(10f, 18.8f); lineTo(14f, 18.8f)
        }
        // Little waveform on screen
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.5f, fill = null) {
            moveTo(8.5f, 11.5f); lineTo(10f, 9f); lineTo(12f, 13.5f); lineTo(14f, 8.5f); lineTo(15.5f, 11.5f)
        }
    }.build()
}

/** Phone + FM-1 linked silhouette (Onboarding: Hybrid mode). */
val HybridIcon: ImageVector by lazy {
    ImageVector.Builder("hybrid", 24.dp, 24.dp, 24f, 24f).apply {
        // Compact phone (left)
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.7f, fill = null) {
            moveTo(2.5f, 5.5f); lineTo(8.5f, 5.5f); lineTo(8.5f, 18.5f); lineTo(2.5f, 18.5f); close()
        }
        // Link bridge
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.7f, fill = null) {
            moveTo(8.5f, 12f); lineTo(11.5f, 12f)
        }
        // Compact FM-1 (right)
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.7f, fill = null) {
            moveTo(11.5f, 7.5f); lineTo(21.5f, 7.5f); lineTo(21.5f, 16.5f); lineTo(11.5f, 16.5f); close()
        }
        path(fill = SolidColor(Color.Black)) {
            moveTo(13f, 9.2f); lineTo(16f, 9.2f); lineTo(16f, 11.8f); lineTo(13f, 11.8f); close()
        }
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.2f, fill = null) {
            moveTo(13f, 14f); lineTo(20f, 14f)
        }
    }.build()
}

/** Three horizontal slider tracks (Sound editor & Controls). */
val TuneIcon: ImageVector by lazy {
    ImageVector.Builder("tune", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f, fill = null) {
            moveTo(3f, 6f); lineTo(21f, 6f)
            moveTo(3f, 12f); lineTo(21f, 12f)
            moveTo(3f, 18f); lineTo(21f, 18f)
        }
        for ((x, y) in listOf(8f to 6f, 16f to 12f, 10f to 18f)) {
            path(fill = SolidColor(Color.Black)) {
                moveTo(x - 2.1f, y); arcToRelative(2.1f, 2.1f, 0f, true, true, 4.2f, 0f)
                arcToRelative(2.1f, 2.1f, 0f, true, true, -4.2f, 0f); close()
            }
        }
    }.build()
}

/** Mini piano keyboard (Editor audition keys & MIDI learn). */
val KeyboardIcon: ImageVector by lazy {
    ImageVector.Builder("keyboard", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f, fill = null) {
            moveTo(3f, 6f); lineTo(21f, 6f); lineTo(21f, 18f); lineTo(3f, 18f); close()
            moveTo(7.5f, 12f); lineTo(7.5f, 18f)
            moveTo(12f, 12f); lineTo(12f, 18f)
            moveTo(16.5f, 12f); lineTo(16.5f, 18f)
        }
        for (x in listOf(6.2f, 10.7f, 15.2f)) {
            path(fill = SolidColor(Color.Black)) {
                moveTo(x, 6f); lineTo(x + 2.6f, 6f); lineTo(x + 2.6f, 12.2f); lineTo(x, 12.2f); close()
            }
        }
    }.build()
}

/** Download arrow into tray (Save editor offline). */
val SaveOfflineIcon: ImageVector by lazy {
    ImageVector.Builder("save_offline", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.9f, fill = null) {
            moveTo(12f, 4f); lineTo(12f, 14.5f)
            moveTo(8f, 11f); lineTo(12f, 15f); lineTo(16f, 11f)
            moveTo(4.5f, 17.5f); lineTo(4.5f, 19.5f); lineTo(19.5f, 19.5f); lineTo(19.5f, 17.5f)
        }
    }.build()
}

/** Checkmark inside tray (Editor saved offline / sync). */
val OfflineDoneIcon: ImageVector by lazy {
    ImageVector.Builder("offline_done", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.9f, fill = null) {
            moveTo(6.5f, 11.5f); lineTo(10.5f, 15.5f); lineTo(18f, 7.5f)
            moveTo(4.5f, 18.5f); lineTo(19.5f, 18.5f)
        }
    }.build()
}

/** Swatch palette (Panel colours). */
val PaletteIcon: ImageVector by lazy {
    ImageVector.Builder("palette", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f, fill = null) {
            moveTo(12f, 3f); arcToRelative(9f, 9f, 0f, true, true, -0.01f, 0f); close()
        }
        for ((x, y) in listOf(8.5f to 9.5f, 12f to 7.5f, 15.5f to 9.5f, 15f to 14f)) {
            path(fill = SolidColor(Color.Black)) {
                moveTo(x - 1.3f, y); arcToRelative(1.3f, 1.3f, 0f, true, true, 2.6f, 0f)
                arcToRelative(1.3f, 1.3f, 0f, true, true, -2.6f, 0f); close()
            }
        }
    }.build()
}

/** Corner brackets (Performance mode). */
val FullscreenIcon: ImageVector by lazy {
    ImageVector.Builder("fullscreen", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.9f, fill = null) {
            moveTo(4f, 9f); lineTo(4f, 4f); lineTo(9f, 4f)
            moveTo(15f, 4f); lineTo(20f, 4f); lineTo(20f, 9f)
            moveTo(20f, 15f); lineTo(20f, 20f); lineTo(15f, 20f)
            moveTo(9f, 20f); lineTo(4f, 20f); lineTo(4f, 15f)
        }
    }.build()
}

/** Audio waveform bars (Audio & Recording). */
val AudioWaveIcon: ImageVector by lazy {
    ImageVector.Builder("audio_wave", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 2f, fill = null) {
            moveTo(4f, 10f); lineTo(4f, 14f)
            moveTo(8f, 7f); lineTo(8f, 17f)
            moveTo(12f, 4f); lineTo(12f, 20f)
            moveTo(16f, 7.5f); lineTo(16f, 16.5f)
            moveTo(20f, 10f); lineTo(20f, 14f)
        }
    }.build()
}

/** Stacked storage bars (Storage & offline data). */
val StorageIcon: ImageVector by lazy {
    ImageVector.Builder("storage", 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f, fill = null) {
            moveTo(4f, 5f); lineTo(20f, 5f); lineTo(20f, 10f); lineTo(4f, 10f); close()
            moveTo(4f, 14f); lineTo(20f, 14f); lineTo(20f, 19f); lineTo(4f, 19f); close()
        }
        for (y in listOf(7.5f, 16.5f)) {
            path(fill = SolidColor(Color.Black)) {
                moveTo(7f - 1f, y); arcToRelative(1f, 1f, 0f, true, true, 2f, 0f)
                arcToRelative(1f, 1f, 0f, true, true, -2f, 0f); close()
            }
        }
    }.build()
}

/** Compact green FM-1 hardware icon badge for the Play header (~32 dp instead of a wide text pill). */
@Composable
fun Fm1ConnectedBadge(
    deviceName: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier = modifier
            .height(30.dp)
            .clip(shape)
            .background(Tokens.green.copy(alpha = 0.16f))
            .border(1.dp, Tokens.green.copy(alpha = 0.6f), shape)
            .clickable(onClickLabel = "FM-1 hardware connected", onClick = onClick)
            .semantics { contentDescription = "FM-1 connected: $deviceName. Open Studio & FM-1" }
            .padding(horizontal = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Fm1Icon, null, Modifier.size(18.dp), tint = Tokens.green)
    }
}

@Composable
fun SaveChip(state: SaveState, onClick: () -> Unit) {
    val (icon, text, tint) = when (state) {
        is SaveState.Saved -> Triple(Icons.Filled.CheckCircle, "Saved", Tokens.green)
        SaveState.Saving -> Triple(Icons.Filled.Refresh, "Saving…", Tokens.dim)
        is SaveState.Failed -> Triple(Icons.Filled.Warning, "Save failed", Tokens.amber)
        SaveState.NotSaved -> Triple(null, "Not saved yet", Tokens.dim)
    }
    AssistChip(
        onClick = onClick,
        label = { Text(text) },
        leadingIcon = icon?.let { { Icon(it, null, Modifier.size(AssistChipDefaults.IconSize), tint = tint) } },
    )
}

/** DIN glyph, an activity dot that flashes 120 ms per message, and the count of active sources. */
@Composable
fun MidiChip(activity: Long, sources: Int, hint: Boolean, compact: Boolean = false, onClick: () -> Unit) {
    var lit by remember { mutableStateOf(false) }
    LaunchedEffect(activity) {
        if (activity != 0L) { lit = true; delay(120); lit = false }
    }
    if (compact) {
        val shape = RoundedCornerShape(10.dp)
        Row(
            modifier = Modifier
                .height(30.dp)
                .clip(shape)
                .background(Tokens.well.copy(alpha = 0.7f))
                .border(1.dp, if (lit || hint) Tokens.amber.copy(alpha = 0.55f) else Tokens.line.copy(alpha = 0.6f), shape)
                .clickable(onClick = onClick)
                .semantics { contentDescription = "MIDI, $sources sources" + if (hint) ", USB hint" else "" }
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(DinIcon, null, Modifier.size(15.dp), tint = if (sources > 0) Tokens.ink else Tokens.dim)
            Canvas(Modifier.size(6.dp)) {
                drawCircle(if (lit) Tokens.amber else if (sources > 0) Tokens.green.copy(alpha = 0.7f) else Tokens.line)
            }
            if (sources > 0) {
                Text("$sources", style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp), color = Tokens.ink)
            }
            if (hint) Canvas(Modifier.size(5.dp)) { drawCircle(Tokens.amber, style = Stroke(1.3.dp.toPx())) }
        }
        return
    }
    AssistChip(
        onClick = onClick,
        modifier = Modifier.semantics { contentDescription = "MIDI, $sources sources" + if (hint) ", USB hint" else "" },
        label = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Canvas(Modifier.size(7.dp)) {
                    drawCircle(if (lit) Tokens.amber else Tokens.line)
                }
                Text(if (sources > 0) "MIDI $sources" else "MIDI")
                if (hint) Canvas(Modifier.size(6.dp)) { drawCircle(Tokens.amber, style = Stroke(1.5.dp.toPx())) }
            }
        },
        leadingIcon = { Icon(DinIcon, null, Modifier.size(AssistChipDefaults.IconSize)) },
    )
}

/**
 * "240 MHz · 42%": amber over 80% of the audio time, red while dropping out. [compact] (a phone
 * in portrait): tight icon-height pill. Collects [statusFlow] locally so parents never recompose at 10 Hz.
 */
@Composable
fun LoadChip(statusFlow: StateFlow<EngineStatus>, compact: Boolean = false, onClick: () -> Unit) {
    val s by statusFlow.collectAsState()
    val load = (s.load * 100).toInt()
    val color = when {
        s.late > 0 -> Tokens.error
        s.load > 0.8 -> Tokens.amber
        else -> Tokens.ink
    }
    val text = when {
        s.speed <= 0 -> if (compact) "${s.mhz}M" else "${s.mhz} MHz"
        compact -> if (s.mhz >= 240) "$load%" else "${s.mhz}M"
        else -> "${s.mhz} MHz · $load%"
    }
    if (compact) {
        val shape = RoundedCornerShape(10.dp)
        Box(
            modifier = Modifier
                .height(30.dp)
                .clip(shape)
                .background(Tokens.well.copy(alpha = 0.7f))
                .border(1.dp, if (s.late > 0) Tokens.error.copy(alpha = 0.6f) else Tokens.line.copy(alpha = 0.6f), shape)
                .clickable(onClick = onClick)
                .padding(horizontal = 7.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(text, style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, fontFeatureSettings = "tnum"), color = color)
        }
        return
    }
    AssistChip(onClick = onClick, label = { Text(text, color = color) })
}

enum class Dest(val label: String) { Play("Play"), Library("Library"), Saves("Saves"), Midi("MIDI"), Settings("Settings") }

@Composable
fun HarborRail(current: Dest, go: (Dest) -> Unit) {
    NavigationRail(containerColor = Tokens.bar) {
        Spacer(Modifier.width(8.dp))
        for (d in Dest.entries) {
            NavigationRailItem(
                selected = d == current,
                onClick = { go(d) },
                icon = {
                    Icon(
                        when (d) {
                            Dest.Play -> Icons.Filled.PlayArrow
                            Dest.Library -> Icons.AutoMirrored.Filled.List
                            Dest.Saves -> Icons.Filled.CheckCircle
                            Dest.Midi -> DinIcon
                            Dest.Settings -> Icons.Filled.Settings
                        },
                        null,
                    )
                },
                label = { Text(d.label) },
            )
        }
    }
}

/**
 * Record: a red dot in a ring (long-press switches source between Emulated, Hardware, and Studio Both).
 * While recording, a red pill with the elapsed time and a stop square; tapping it stops.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RecordButton(
    recording: Boolean,
    frames: Long,
    enabled: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    sourceBadge: String? = null,
    elapsedMsOverride: Long? = null,
) {
    if (!recording) {
        val shape = RoundedCornerShape(14.dp)
        Row(
            Modifier
                .height(36.dp)
                .clip(shape)
                .combinedClickable(
                    enabled = enabled,
                    onClickLabel = "Record",
                    onClick = onStart,
                    onLongClickLabel = "Choose recording source",
                    onLongClick = onLongClick,
                )
                .padding(horizontal = if (sourceBadge != null) 8.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            val ring = if (enabled) Tokens.ink else Tokens.faint
            val dot = if (enabled) Tokens.rec else Tokens.faint
            Canvas(Modifier.size(20.dp).semantics { contentDescription = "Record" }) {
                drawCircle(ring, radius = size.minDimension / 2 - 1.dp.toPx(), style = Stroke(1.6.dp.toPx()))
                drawCircle(dot, radius = size.minDimension * 0.27f)
            }
            if (sourceBadge != null) {
                Text(
                    sourceBadge,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = if (enabled) Tokens.amberHi else Tokens.faint,
                )
            }
        }
        return
    }
    val pulse by rememberInfiniteTransition(label = "rec").animateFloat(
        1f, 0.25f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "rec dot",
    )
    val time = if (elapsedMsOverride != null) recordTimeMs(elapsedMsOverride) else recordTime(frames)
    val shape = RoundedCornerShape(16.dp)
    Row(
        Modifier
            .padding(horizontal = 2.dp)
            .height(32.dp)
            .clip(shape)
            .background(Tokens.rec.copy(alpha = 0.16f))
            .border(1.dp, Tokens.rec.copy(alpha = 0.6f), shape)
            .clickable(onClickLabel = "Stop recording", onClick = onStop)
            .semantics(mergeDescendants = true) { contentDescription = "Recording, $time. Stop recording" }
            .padding(start = 10.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        // the dot fades on its own layer: nothing else redraws for it
        Box(Modifier.size(8.dp).graphicsLayer { alpha = pulse }.background(Tokens.rec, CircleShape))
        if (sourceBadge != null) {
            Text(sourceBadge, style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp), color = Tokens.amberHi)
        }
        Text(time, style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"), color = Tokens.ink)
        Box(Modifier.size(9.dp).background(Tokens.ink, RoundedCornerShape(2.dp)))
    }
}

/** "0:42", "12:05", "1:02:09" */
fun recordTime(frames: Long): String {
    val s = frames.coerceAtLeast(0) / 44_100
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

fun recordTimeMs(ms: Long): String {
    val s = ms.coerceAtLeast(0L) / 1000L
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

fun timeOf(ms: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(ms))

/** The performance banner's condition (ui-spec §10.3), from a second-by-second status stream. */
class PerfWatch {
    private var lateSeconds = 0
    private var lastStarved = -1L
    private var lastSecond = 0L

    enum class Problem { None, CantKeepUp, Buffer, Device }

    fun update(s: EngineStatus, lowLatency: Boolean, nowMs: Long): Problem {
        if (nowMs - lastSecond < 1000) return current
        lastSecond = nowMs
        val dropped = lastStarved >= 0 && s.starved > lastStarved
        lastStarved = s.starved
        lateSeconds = if (dropped) lateSeconds + 1 else 0
        current = when {
            lateSeconds < 5 -> Problem.None
            s.load > 0.95 && (s.mhz <= 120 || !s.autoClock) -> Problem.CantKeepUp
            s.load > 0.95 -> Problem.None // the automatic clock is on it
            // busy enough that the dropouts are the emulator's, not the buffer's: the automatic
            // clock steps in if it gets worse
            s.load > 0.87 -> if (s.autoClock) Problem.None else Problem.CantKeepUp
            lowLatency -> Problem.Buffer
            else -> Problem.Device
        }
        return current
    }

    var current = Problem.None
        private set
}
