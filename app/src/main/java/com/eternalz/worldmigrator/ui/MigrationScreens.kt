package com.eternalz.worldmigrator.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Preview
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.eternalz.worldmigrator.Change
import com.eternalz.worldmigrator.Player
import com.eternalz.worldmigrator.UiState

@Composable
fun MatchScreen(state: UiState, pickServer: () -> Unit, map: (String, String?) -> Unit, overwrite: (String, Boolean) -> Unit, version: (Boolean) -> Unit, preview: () -> Unit) {
    Header("Match the new records", "Nothing is selected automatically. Match each new server record to yourself or a friend from the original world.", Icons.Filled.People)
    val discovery = state.discovery
    if (discovery == null) return
    Section("Worlds being compared") {
        Text("Original: ${state.originalName ?: "selected"}", fontWeight = FontWeight.SemiBold)
        Text("Server: ${state.serverName ?: "selected"}", fontWeight = FontWeight.SemiBold)
        Text("Versions: ${discovery.original.versionText} → ${discovery.server.versionText}", color = Muted)
        Secondary("Pick another server export", !state.busy, onClick = pickServer)
    }
    if (discovery.newPlayers.isEmpty()) {
        Info(discovery.message ?: "No new server player records were found. Join once, leave, stop BDS, and download again.", warning = true)
        if (discovery.recognized.isNotEmpty()) Text("Recognized original records: ${discovery.recognized.joinToString()}", color = Muted)
        return
    }
    Info("New records are identified by comparing the original and server worlds. XUIDs are not stored; never guess from a UUID alone.")
    discovery.newPlayers.forEach { target ->
        val selected = state.mapping[target.key]
        Section("New server record") {
            PlayerCard(target)
            MappingPicker(target, discovery.original.players, selected, state.mapping, !state.busy) { map(target.key, it) }
            if (target.used) {
                Info("This record already has items or XP. Leave it untouched unless you are certain it is the right account.", warning = true)
                CheckRow("Allow overwrite for this specific record", state.overwrite.contains(target.key), !state.busy) { overwrite(target.key, it) }
            }
        }
    }
    if (discovery.original.players.isNotEmpty()) {
        Section("Original players (for comparison)") { discovery.original.players.forEach { PlayerCard(it) } }
    }
    if (discovery.original.version.isEmpty() || discovery.server.version.isEmpty() || (discovery.original.version.size >= 3 && discovery.server.version.size >= 3 && discovery.server.version.take(3).zip(discovery.original.version.take(3)).firstOrNull { it.first != it.second }?.let { it.first < it.second } == true)) {
        Info("The world versions are missing or the server is older. Updating BDS is safer.", warning = true)
        CheckRow("I understand the risk; allow a version mismatch", state.allowVersionMismatch, !state.busy, version)
    }
    Primary("Preview changes", state.mapping.isNotEmpty() && !state.busy, Icons.Filled.Preview, preview)
    Text("Unmapped records will not be changed.", color = Muted, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun MappingPicker(target: Player, sources: List<Player>, selected: String?, mappings: Map<String, String>, enabled: Boolean, onSelect: (String?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val selectedPlayer = sources.firstOrNull { selector(it) == selected }
    Text("Match this record to", fontWeight = FontWeight.SemiBold)
    OutlinedButton({ expanded = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Text(selectedPlayer?.let { if (it.key == "~local_player") "Me (phone host)" else "Friend · ${it.displayKey}" } ?: "Leave untouched / choose a player")
        Spacer(Modifier.weight(1f)); Icon(Icons.Filled.ExpandMore, null)
    }
    DropdownMenu(expanded, { expanded = false }) {
        DropdownMenuItem({ Text("Leave untouched") }, { onSelect(null); expanded = false })
        sources.forEach { source ->
            val key = selector(source)
            val used = mappings.any { it.key != target.key && it.value == key }
            DropdownMenuItem({ Text(if (source.key == "~local_player") "Me (phone host)" else "Friend · ${source.displayKey}") }, { onSelect(key); expanded = false }, enabled = !used)
        }
    }
}

private fun selector(player: Player): String = if (player.key == "~local_player") "local" else player.key

@Composable
fun PreviewScreen(state: UiState, apply: () -> Unit) {
    val plan = state.plan ?: return
    Header("Preview every change", "Dry run only. Nothing has been written. Review the items, XP, position and all changed fields.", Icons.Filled.Preview)
    Section("Plan ${plan.planId}") {
        Text("${plan.players.size} player match(es) · ${plan.recordCount} record(s) would be written", fontWeight = FontWeight.SemiBold)
        Text("No player or pointer records are created or deleted. Unmapped players stay untouched.", color = Muted)
    }
    plan.warnings.forEach { Info(it, warning = true) }
    plan.players.forEach { player ->
        Section("${player.source.displayKey} → ${player.target.displayKey}") {
            PlayerCard(player.result, "Result after migration")
            Text("XP: ${player.target.xpText} → ${player.result.xpText}")
            Text("Position: ${player.target.positionText} → ${player.result.positionText}")
            listOf("Inventory", "Armor", "Offhand", "EnderChestInventory").forEach { group ->
                val items = player.result.items[group].orEmpty()
                Expand("$group (${items.size} stacks)") {
                    if (items.isEmpty()) Text("Empty", color = Muted) else items.forEach { Text(it, color = Text) }
                }
            }
            if (player.kept.isNotEmpty()) Text("Kept from BDS: ${player.kept.joinToString()}", color = Blue, style = MaterialTheme.typography.bodySmall)
            if (player.dropped.isNotEmpty()) Text("Removed: ${player.dropped.joinToString()}", color = Warning, style = MaterialTheme.typography.bodySmall)
            if (player.serverOnly.isNotEmpty()) Text("Server-only tags left as-is: ${player.serverOnly.joinToString()}", color = Muted, style = MaterialTheme.typography.bodySmall)
            Expand("Every changed field (${player.changes.size})") { Changes(player.changes) }
        }
    }
    Section("Pet, lead and village references") {
        if (plan.references.isEmpty()) Text("No owner references need repointing.", color = Muted)
        plan.references.forEach { ref -> Expand(ref.key) { Changes(ref.changes) } }
    }
    Info("Applying creates a full backup, writes to a staged copy, reopens the database and compares every record before export.")
    Primary("Apply migration", !state.busy, Icons.Filled.Security, apply)
}

@Composable
private fun Changes(changes: List<Change>) {
    if (changes.isEmpty()) { Text("No field changes.", color = Muted); return }
    changes.forEach { change ->
        Column(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(change.field, fontWeight = FontWeight.SemiBold)
            Text("Before: ${change.before}", color = Muted, style = MaterialTheme.typography.bodySmall)
            Text("After: ${change.after}", color = Text, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun Expand(title: String, content: @Composable () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
            Icon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null, tint = Accent)
        }
        if (expanded) Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) { content() }
    }
}

@Composable
fun DoneScreen(state: UiState, saveOutput: () -> Unit, saveBackup: () -> Unit, startOver: () -> Unit) {
    val applied = state.applied ?: return
    Header("Migration verified", "The server-ready world is ready to save. Your picked files were not modified.", Icons.Filled.CheckCircle)
    SuccessBanner("Verified every database record and ${applied.outputFiles} output files. Backup: ${applied.backupFiles} files.")
    Section("Save both files") {
        Info("Save the backup before replacing the world on BDS. Keep it until you have joined and checked everything in game.", warning = true)
        Primary(if (state.backupSaved) "Save another backup copy" else "Save backup (.zip)", !state.busy, Icons.Filled.Download, saveBackup)
        Primary(if (state.outputSaved) "Save another world copy" else "Save server-ready .mcworld", !state.busy, Icons.Filled.ArrowForward, saveOutput)
        Text("Choose a folder; a new file is created. Existing files are never overwritten.", color = Muted, style = MaterialTheme.typography.bodySmall)
    }
    Section("Upload to BDS") {
        Text("1. Keep BDS stopped and keep the old world separately.")
        Text("2. Extract the saved .mcworld into a new world folder (level.dat must be at its root).")
        Text("3. Replace the server world folder, then start BDS and check in game.")
        Text("4. Do not upload any db.pre-migration folders; they are excluded from the saved world.", color = Muted)
    }
    Secondary("Start another migration", !state.busy, onClick = startOver)
}
