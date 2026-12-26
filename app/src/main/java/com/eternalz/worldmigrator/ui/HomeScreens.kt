package com.eternalz.worldmigrator.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.eternalz.worldmigrator.UiState
import java.io.File

@Composable
fun HomeScreen(state: UiState, pickOriginal: () -> Unit, pickBackup: () -> Unit, internalBackup: (File) -> Unit) {
    Header("Bring your player home.", "Move your Bedrock phone inventory, XP and position to a dedicated server.", Icons.Filled.Home)
    Section("Start a migration") {
        Text("You will choose the original phone world and a server world downloaded after everyone joins once.", color = Muted)
        Primary("Pick original .mcworld", !state.busy, Icons.Filled.FolderOpen, pickOriginal)
        Info("Works fully offline. Picked files are never modified; all work happens on private copies.")
    }
    Section("Restore from backup") {
        Text("Restore a backup made by this app. This also reverts any play after that backup.", color = Muted)
        Secondary("Pick backup .zip", !state.busy, Icons.Filled.Restore, pickBackup)
        if (state.backups.isNotEmpty()) {
            Text("Backups in this app", color = Muted, style = MaterialTheme.typography.labelLarge)
            state.backups.take(5).forEach { file -> Secondary(file.name, !state.busy, Icons.Filled.Restore) { internalBackup(file) } }
        }
    }
    Section("What stays safe") {
        SafetyRow("No player records are created or deleted.")
        SafetyRow("Unmapped players and pointer records stay untouched.")
        SafetyRow("Server identity, abilities and permissions stay on the server record.")
    }
}

@Composable
private fun SafetyRow(text: String) {
    Row(Modifier.fillMaxWidth().background(SurfaceHigh, RoundedCornerShape(10.dp)).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("✓", color = Accent, fontWeight = FontWeight.Bold); Text(text, color = Text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
fun InstructionsScreen(state: UiState, pickOriginal: () -> Unit, pickServer: () -> Unit) {
    Header("Join the server once", "Do this before picking the server export. XUIDs are not stored in the world.", Icons.Filled.CloudDownload)
    Section("Original world") {
        Text(state.originalName ?: "Original selected", fontWeight = FontWeight.SemiBold)
        Text("${state.original?.players?.size ?: 0} player record(s) · version ${state.original?.versionText ?: "Unknown"}", color = Muted)
        Secondary("Change original .mcworld", !state.busy, Icons.Filled.FolderOpen, pickOriginal)
    }
    Section("On your BDS server") {
        Instruction(1, "Upload the original world to BDS", "Keep online-mode=true. Do not change login mode.")
        Instruction(2, "Join once without picking anything up", "Each player you want to migrate must join, then leave. Do not pick up items or XP.")
        Instruction(3, "Stop the server", "Wait until BDS has fully stopped before copying or downloading the world.")
        Instruction(4, "Download the server world", "Choose the exported .mcworld with the new player records. The app will compare it to the original.")
    }
    Info("If a friend already has their items and no new record appears, their old record was recognized; leave it untouched.")
    Primary("Pick server .mcworld", !state.busy, Icons.Filled.UploadFile, pickServer)
}

@Composable
private fun Instruction(number: Int, title: String, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(number.toString().padStart(2, '0'), color = Accent, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 2.dp))
        Column { Text(title, fontWeight = FontWeight.SemiBold); Spacer(Modifier.height(2.dp)); Text(text, color = Muted, style = MaterialTheme.typography.bodyMedium) }
    }
}

@Composable
fun RestoreScreen(state: UiState, pickBackup: () -> Unit, restore: (Boolean) -> Unit, save: () -> Unit) {
    var confirmed by remember { mutableStateOf(false) }
    Header("Restore a backup", "Restores the complete world from before migration; it does not overwrite your picked backup.", Icons.Filled.Restore)
    Section("Backup") {
        Text(state.restoreName ?: "No backup selected", fontWeight = FontWeight.SemiBold)
        Secondary("Pick another backup", !state.busy, Icons.Filled.FolderOpen, pickBackup)
    }
    Info("Restoring also reverts any play after the backup. Keep the current server world separately before replacing it.", warning = true)
    CheckRow("I understand that play after this backup will be reverted.", confirmed, !state.busy) { confirmed = it }
    Primary("Validate and restore", confirmed && !state.busy, Icons.Filled.Restore) { restore(true) }
    state.restored?.let { restored ->
        SuccessBanner("Restored and verified: ${restored.outputFiles} files. The backup was not modified.")
        Primary(if (state.restoredSaved) "Save another copy" else "Save restored .mcworld", !state.busy, Icons.Filled.ArrowForward, save)
        Text("Choose a folder; a new file is created and existing files are never overwritten.", color = Muted, style = MaterialTheme.typography.bodySmall)
    }
}
