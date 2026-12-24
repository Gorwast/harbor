package com.markwhite.harbor.ui.panel

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.markwhite.harbor.midi.ArpMode
import com.markwhite.harbor.midi.ExpressiveEngine
import com.markwhite.harbor.midi.ExpressiveTheory
import com.markwhite.harbor.midi.MotionModulator
import com.markwhite.harbor.ui.theme.Tokens

/**
 * Controller shared down to [KeybedArea] and [Keybed] via [LocalExpressive] so enabling or
 * interacting with the expressive overlay never forces recomposition of the upper panel or LCD.
 */
@Stable
class ExpressiveController(
    val engine: ExpressiveEngine,
    val motion: MotionModulator,
    val visible: Boolean,
    val onToggleTilt: (Boolean) -> Unit,
    val onClose: () -> Unit,
)

val LocalExpressive = staticCompositionLocalOf<ExpressiveController?> { null }

/**
 * Collapsible expressive performance ribbon sitting directly above the keybed:
 * - Row 1: Root, Scale, Voicing, Arp/Generative mode, Tilt (+ Zero), and 3D Slide toggles
 * - Row 2: 7 diatonic chord pads (zero-latency touch down/up) + Omnichord-style Strum strip
 */
@Composable
fun ExpressiveBar(
    controller: ExpressiveController,
    finish: Finish,
    modifier: Modifier = Modifier,
) {
    val st by controller.engine.state.collectAsState()
    val accent = finish.accent

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = Color(0xFF1A1B1E),
        border = BorderStroke(1.dp, Tokens.line.copy(alpha = 0.7f)),
    ) {
        Column(
            Modifier.padding(horizontal = 6.dp, vertical = 5.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            // Row 1: compact control pills (horizontally scrollable on narrow screens)
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MiniPill(
                    text = "${ExpressiveTheory.NOTE_NAMES[st.root]} ${st.scale.label}",
                    active = false,
                    accent = accent,
                    onClick = { controller.engine.cycleScale() },
                )
                MiniPill(
                    text = "Key ${ExpressiveTheory.NOTE_NAMES[st.root]}",
                    active = false,
                    accent = accent,
                    onClick = { controller.engine.cycleRoot() },
                )
                MiniPill(
                    text = st.voicing.label,
                    active = false,
                    accent = accent,
                    onClick = { controller.engine.cycleVoicing() },
                )
                MiniPill(
                    text = st.arpMode.label,
                    active = st.arpMode != ArpMode.Off,
                    accent = accent,
                    onClick = { controller.engine.cycleArpMode() },
                )
                MiniPill(
                    text = "3D Slide",
                    active = st.slideModEnabled,
                    accent = accent,
                    onClick = { controller.engine.setSlideModEnabled(!st.slideModEnabled) },
                )
                if (controller.motion.isAvailable) {
                    MiniPill(
                        text = if (st.tiltModEnabled) "Tilt ON" else "Tilt",
                        active = st.tiltModEnabled,
                        accent = Tokens.green,
                        onClick = { controller.onToggleTilt(!st.tiltModEnabled) },
                    )
                    if (st.tiltModEnabled) {
                        MiniPill(
                            text = "Zero",
                            active = false,
                            accent = accent,
                            onClick = {
                                controller.motion.recenter()
                                controller.engine.resetModulation()
                            },
                        )
                    }
                }
                MiniPill(
                    text = "✕",
                    active = false,
                    accent = Tokens.dim,
                    onClick = controller.onClose,
                )
            }

            // Row 2: 7 diatonic chord pads + Omnichord-style strum touch strip
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(38.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (deg in 0 until 7) {
                    val active = st.activeDegree == deg
                    val selected = st.lastDegree == deg
                    val label = ExpressiveTheory.romanLabel(st.scale, deg)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(7.dp))
                            .background(
                                when {
                                    active -> accent.copy(alpha = 0.34f)
                                    selected -> Color(0xFF282A30)
                                    else -> Color(0xFF222328)
                                },
                            )
                            .border(
                                width = 1.dp,
                                color = when {
                                    active -> accent
                                    selected -> accent.copy(alpha = 0.45f)
                                    else -> Tokens.line.copy(alpha = 0.5f)
                                },
                                shape = RoundedCornerShape(7.dp),
                            )
                            .pointerInput(deg) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val down = awaitPointerEvent()
                                        if (down.changes.any { it.pressed }) {
                                            down.changes.forEach { it.consume() }
                                            controller.engine.pressChord(deg)
                                            while (true) {
                                                val ev = awaitPointerEvent()
                                                ev.changes.forEach { it.consume() }
                                                if (ev.changes.none { it.pressed }) break
                                            }
                                            controller.engine.releaseChord(deg)
                                        }
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 11.sp,
                                fontWeight = if (active || selected) FontWeight.Bold else FontWeight.Medium,
                            ),
                            color = if (active) accent else Tokens.ink,
                            maxLines = 1,
                        )
                    }
                }

                // Horizontal Omnichord-style strum strip
                Box(
                    modifier = Modifier
                        .weight(2.2f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(7.dp))
                        .background(
                            Brush.horizontalGradient(
                                listOf(
                                    Color(0xFF23252B),
                                    accent.copy(alpha = 0.22f),
                                    Color(0xFF23252B),
                                ),
                            ),
                        )
                        .border(1.dp, accent.copy(alpha = 0.55f), RoundedCornerShape(7.dp))
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val active = ev.changes.firstOrNull { it.pressed }
                                    if (active != null) {
                                        active.consume()
                                        val normX = (active.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                        controller.engine.strumMove(normX)
                                    } else {
                                        controller.engine.strumRelease()
                                    }
                                }
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "STRUM",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 10.sp,
                            letterSpacing = 1.2.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = accent,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun MiniPill(
    text: String,
    active: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .widthIn(min = 28.dp)
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(6.dp),
        color = if (active) accent.copy(alpha = 0.24f) else Color(0xFF25262B),
        border = BorderStroke(1.dp, if (active) accent else Tokens.line.copy(alpha = 0.55f)),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
            color = if (active) accent else Tokens.ink,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
        )
    }
}
