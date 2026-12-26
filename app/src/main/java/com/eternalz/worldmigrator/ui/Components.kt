package com.eternalz.worldmigrator.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.eternalz.worldmigrator.Player

@Composable
fun Header(title: String, subtitle: String, icon: ImageVector = Icons.Filled.Info) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.size(52.dp).background(AccentDark, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = Accent, modifier = Modifier.size(28.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp)); Text(subtitle, color = Muted, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
fun Section(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (title != null) Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
fun Info(text: String, warning: Boolean = false) {
    val color = if (warning) Warning else Blue
    Row(Modifier.fillMaxWidth().background(color.copy(alpha = 0.10f), RoundedCornerShape(12.dp)).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(if (warning) Icons.Filled.Warning else Icons.Filled.Info, null, tint = color, modifier = Modifier.size(20.dp))
        Text(text, color = if (warning) Warning else Text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
fun Primary(text: String, enabled: Boolean = true, icon: ImageVector? = null, onClick: () -> Unit) {
    Button(onClick, enabled = enabled, modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(12.dp), colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = Background)) {
        if (icon != null) { Icon(icon, null); Spacer(Modifier.width(8.dp)) }
        Text(text, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun Secondary(text: String, enabled: Boolean = true, icon: ImageVector? = null, onClick: () -> Unit) {
    OutlinedButton(onClick, enabled = enabled, modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(12.dp)) {
        if (icon != null) { Icon(icon, null); Spacer(Modifier.width(8.dp)) }
        Text(text, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun PlayerCard(player: Player, title: String? = null) {
    Section(title ?: player.displayKey) {
        if (player.key != "~local_player") Text(player.key, color = Muted, style = MaterialTheme.typography.labelSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Stat("Level", (player.level ?: 0).toString())
            Stat("Stacks", player.totalItems.toString())
            Stat("Dimension", player.dimension?.toString() ?: "?")
        }
        Text("XP: ${player.xpText}", color = Muted)
        Text("Position: ${player.positionText}", color = Muted)
        Text("Inventory ${player.counts["Inventory"] ?: 0} · Armour ${player.counts["Armor"] ?: 0} · Offhand ${player.counts["Offhand"] ?: 0} · Ender chest ${player.counts["EnderChestInventory"] ?: 0}", color = Muted, style = MaterialTheme.typography.bodySmall)
        if (player.pointers.isNotEmpty()) Text("${player.pointers.size} pointer record(s) · not player data", color = Blue, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Stat(label: String, value: String) {
    Column(Modifier.background(SurfaceHigh, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text(label, color = Muted, style = MaterialTheme.typography.labelSmall)
        Text(value, color = Text, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun CheckRow(text: String, checked: Boolean, enabled: Boolean = true, onChecked: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Checkbox(checked, onChecked, enabled = enabled)
        Text(text, color = if (enabled) Text else Muted, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
fun Confirm(title: String, text: String, checkbox: String, button: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    var checked by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { Text(text); CheckRow(checkbox, checked, onChecked = { checked = it }) }
    }, confirmButton = { TextButton(onConfirm, enabled = checked) { Text(button, color = Accent) } }, dismissButton = { TextButton(onDismiss) { Text("Cancel") } })
}

@Composable
fun ErrorBanner(message: String, details: String? = null) {
    var expanded by remember { mutableStateOf(false) }
    Section {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Icon(Icons.Filled.Warning, null, tint = Error); Text(message, color = Error) }
        if (details != null) {
            TextButton({ expanded = !expanded }) { Text(if (expanded) "Hide technical details" else "Technical details", color = Muted) }
            if (expanded) Text(details, color = Muted, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
fun SuccessBanner(message: String) {
    Row(Modifier.fillMaxWidth().background(AccentDark, RoundedCornerShape(12.dp)).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Filled.CheckCircle, null, tint = Accent); Text(message, color = Accent)
    }
}
