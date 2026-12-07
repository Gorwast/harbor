package com.markwhite.harbor.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.markwhite.harbor.data.FirmwareNotes
import com.markwhite.harbor.data.FirmwareQuickRef
import com.markwhite.harbor.ui.theme.Eyebrow
import com.markwhite.harbor.ui.theme.Mono
import com.markwhite.harbor.ui.theme.Tokens

/**
 * Collapsible quick-reference card for a firmware's button combos, knob pages, and MIDI channel.
 * Used inside FirmwareDetails and the Play screen's wide-layout pane.
 */
@Composable
fun CollapsibleQuickRefCard(
    entryId: String?,
    modifier: Modifier = Modifier,
    initiallyExpanded: Boolean = false,
) {
    val ref = remember(entryId) { FirmwareNotes.quickRefOrGeneral(entryId) }
    var expanded by remember(entryId) { mutableStateOf(initiallyExpanded) }
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = Tokens.well),
        border = BorderStroke(1.dp, Tokens.line.copy(alpha = 0.6f)),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth().clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("QUICK REFERENCE", style = Eyebrow, color = Tokens.amberHi)
                    Text("Button combos, knobs & MIDI", style = MaterialTheme.typography.bodySmall, color = Tokens.dim)
                }
                Icon(
                    if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = if (expanded) "Collapse quick reference" else "Expand quick reference",
                    tint = Tokens.dim,
                )
            }
            AnimatedVisibility(visible = expanded) {
                FirmwareQuickRefBody(ref)
            }
        }
    }
}

/** Full quick-reference body (also used inside the Play screen's modal sheet). */
@Composable
fun FirmwareQuickRefBody(ref: FirmwareQuickRef, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(ref.summary, style = MaterialTheme.typography.bodySmall, color = Tokens.ink)
        if (ref.combos.isNotEmpty()) {
            HorizontalDivider(color = Tokens.line.copy(alpha = 0.5f))
            Text("BUTTONS & COMBOS", style = Eyebrow)
            for ((combo, desc) in ref.combos) {
                QuickRefRow(combo, desc)
            }
        }
        if (ref.knobs.isNotEmpty()) {
            HorizontalDivider(color = Tokens.line.copy(alpha = 0.5f))
            Text("KNOBS & PAGES", style = Eyebrow)
            for ((knob, desc) in ref.knobs) {
                QuickRefRow(knob, desc)
            }
        }
        if (!ref.midi.isNullOrBlank()) {
            HorizontalDivider(color = Tokens.line.copy(alpha = 0.5f))
            Text("MIDI", style = Eyebrow)
            Text(ref.midi, style = MaterialTheme.typography.bodySmall, color = Tokens.dim)
        }
    }
}

@Composable
private fun QuickRefRow(key: String, description: String) {
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(key, style = Mono, color = Tokens.amberHi)
        Text(description, style = MaterialTheme.typography.bodySmall, color = Tokens.dim)
    }
}
