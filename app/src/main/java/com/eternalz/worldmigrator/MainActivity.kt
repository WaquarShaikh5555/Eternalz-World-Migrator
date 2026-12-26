package com.eternalz.worldmigrator

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.eternalz.worldmigrator.ui.Background
import com.eternalz.worldmigrator.ui.Confirm
import com.eternalz.worldmigrator.ui.DoneScreen
import com.eternalz.worldmigrator.ui.ErrorBanner
import com.eternalz.worldmigrator.ui.EternalzTheme
import com.eternalz.worldmigrator.ui.HomeScreen
import com.eternalz.worldmigrator.ui.InstructionsScreen
import com.eternalz.worldmigrator.ui.MatchScreen
import com.eternalz.worldmigrator.ui.Muted
import com.eternalz.worldmigrator.ui.PreviewScreen
import com.eternalz.worldmigrator.ui.RestoreScreen
import com.eternalz.worldmigrator.ui.SuccessBanner
import com.eternalz.worldmigrator.ui.Surface

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { EternalzTheme { MigratorApp() } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MigratorApp(vm: MigrationViewModel = viewModel()) {
    val state by vm.state.collectAsState()
    var showLicense by remember { mutableStateOf(false) }
    var confirmApply by remember { mutableStateOf(false) }
    val originalPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) vm.selectOriginal(uri) }
    val serverPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) vm.selectServer(uri) }
    val backupPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) vm.selectBackup(uri) }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> if (uri != null) vm.save(uri) else vm.cancelExport() }
    val pickOriginal = { originalPicker.launch(arrayOf("*/*")) }
    val pickServer = { serverPicker.launch(arrayOf("*/*")) }
    val pickBackup = { backupPicker.launch(arrayOf("*/*")) }
    val save: (ExportKind) -> Unit = { kind -> vm.export(kind); folderPicker.launch(null) }

    BackHandler(enabled = state.screen != Screen.HOME && !state.busy) { vm.back() }
    Scaffold(
        containerColor = Background,
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("Eternalz World Migrator", fontWeight = FontWeight.Bold) },
                navigationIcon = { if (state.screen != Screen.HOME) IconButton({ vm.back() }, enabled = !state.busy) { Icon(Icons.Filled.ArrowBack, "Back") } },
                actions = { IconButton({ showLicense = true }) { Icon(Icons.Filled.Info, "About and licenses") } },
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(containerColor = Surface, titleContentColor = MaterialTheme.colorScheme.onSurface),
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.error?.let { ErrorBanner(it, state.errorDetails) }
            state.notice?.let { SuccessBanner(it) }
            when (state.screen) {
                Screen.HOME -> HomeScreen(state, pickOriginal, pickBackup, vm::selectInternalBackup)
                Screen.INSTRUCTIONS -> InstructionsScreen(state, pickOriginal, pickServer)
                Screen.MATCH -> MatchScreen(state, pickServer, vm::setMapping, vm::setOverwrite, vm::setVersionMismatch, vm::preview)
                Screen.PREVIEW -> PreviewScreen(state) { confirmApply = true }
                Screen.DONE -> DoneScreen(state, { save(ExportKind.OUTPUT) }, { save(ExportKind.BACKUP) }, vm::reset)
                Screen.RESTORE -> RestoreScreen(state, pickBackup, vm::restore) { save(ExportKind.RESTORED) }
            }
            Spacer(Modifier.height(8.dp))
            Text("Unofficial community tool. Not affiliated with Mojang, Microsoft, or Minecraft.", color = Muted, style = MaterialTheme.typography.bodySmall)
            Text("Offline · arm64-v8a · no internet permission", color = Muted, style = MaterialTheme.typography.labelSmall)
        }
    }

    if (confirmApply) Confirm(
        "Apply this migration?", "A full backup will be created and verified. The picked files will not be modified.",
        "I stopped BDS, reviewed every change, and confirmed these player matches.", "Apply migration",
        { confirmApply = false }, { confirmApply = false; vm.apply(true) },
    )
    if (showLicense) AlertDialog(
        onDismissRequest = { showLicense = false }, title = { Text("About & licenses") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Eternalz World Migrator is an unofficial community tool. It is not affiliated with Mojang, Microsoft, or Minecraft.")
            Text("Uses the supplied mc-migrate engine and Mojang-format LevelDB fork (Amulet-Team, commit 4846fc72).", color = Muted)
            Text(vm.license(), color = Muted, style = MaterialTheme.typography.bodySmall)
            Text("Chaquopy: Copyright (c) 2017-2022 Chaquo Ltd and contributors. MIT license; full text is bundled in assets/licenses/CHAQUOPY-LICENSE.txt.", color = Muted, style = MaterialTheme.typography.bodySmall)
        } }, confirmButton = { TextButton({ showLicense = false }) { Text("Close") } },
    )
}
