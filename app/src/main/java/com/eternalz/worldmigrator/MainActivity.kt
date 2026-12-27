package com.eternalz.worldmigrator

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        McPython.init(this)
        setContent {
            MaterialTheme {
                MigratorApp()
            }
        }
    }
}

private enum class Step { START, INSTRUCTIONS, PREVIEW, DONE }

private fun displayName(context: Context, uri: Uri): String {
    var name: String? = null
    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (idx >= 0 && cursor.moveToFirst()) name = cursor.getString(idx)
    }
    return name ?: uri.lastPathSegment ?: "picked-file"
}

/** Copies a picked file into app storage. The picked file itself is never modified. */
private fun copyUriToFile(context: Context, uri: Uri, dest: File) {
    dest.parentFile?.mkdirs()
    val input = context.contentResolver.openInputStream(uri)
        ?: throw IOException("Could not read the picked file")
    input.use { from -> dest.outputStream().use { to -> from.copyTo(to) } }
}

/**
 * Human label for a player record: their gamertag when the world files
 * carry one, "You (phone world)" for the phone-host record, otherwise a
 * plain Player 1 / Player 2 / … in record order. Raw record keys
 * (player_server_<uuid>…) are never shown to the user.
 */
private fun recordLabel(records: List<PlayerRecord>, key: String): String {
    val idx = records.indexOfFirst { it.key == key }
    records.getOrNull(idx)?.name?.let { return it }
    if (key == "~local_player") return "You (phone world)"
    return "Player ${if (idx >= 0) idx + 1 else 1}"
}

private fun fmt(d: Double?): String =
    d?.let { String.format(Locale.US, "%.2f", it) } ?: "?"

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
}

@Composable
private fun InfoCard(text: String) {
    Card(Modifier.fillMaxWidth()) {
        Text(text, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun MigratorApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var step by remember { mutableStateOf(Step.START) }
    var busy by remember { mutableStateOf<String?>(null) }
    var errorDialog by remember { mutableStateOf<Pair<String, String>?>(null) }
    var sessionDir by remember { mutableStateOf<File?>(null) }
    var originalPath by remember { mutableStateOf<String?>(null) }
    var originalName by remember { mutableStateOf<String?>(null) }
    var originalInfo by remember { mutableStateOf<WorldInfo?>(null) }
    var serverPath by remember { mutableStateOf<String?>(null) }
    var serverName by remember { mutableStateOf<String?>(null) }
    var compare by remember { mutableStateOf<CompareInfo?>(null) }
    // Automatic matching decided by the engine (see mcwire._auto_mappings).
    // There is deliberately no manual picker: the user never chooses who
    // is who, so data cannot be swapped onto the wrong player by a tap.
    var autoPairs by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var autoOverwrite by remember { mutableStateOf<List<String>>(emptyList()) }
    var joinedDone by remember { mutableStateOf(false) }
    var allowOverwrite by remember { mutableStateOf(false) }
    var previewAllowVersion by remember { mutableStateOf(false) }
    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var updateBusy by remember { mutableStateOf(false) }
    var updateMessage by remember { mutableStateOf<String?>(null) }
    var plan by remember { mutableStateOf<PlanInfo?>(null) }
    var offerOverwrite by remember { mutableStateOf(false) }
    var showApplyConfirm by remember { mutableStateOf(false) }
    var showDetails by remember { mutableStateOf(false) }
    var applyResult by remember { mutableStateOf<ApplyResult?>(null) }
    var doneOutputPath by remember { mutableStateOf<String?>(null) }
    var doneIsRestore by remember { mutableStateOf(false) }
    var doneBackupName by remember { mutableStateOf<String?>(null) }
    var savedFlag by remember { mutableStateOf(false) }
    var internalBackups by remember { mutableStateOf<List<File>>(emptyList()) }

    fun ensureSession(): File {
        sessionDir?.let { return it }
        val dir = File(context.filesDir, "work/${System.currentTimeMillis()}")
        dir.mkdirs()
        sessionDir = dir
        return dir
    }

    fun scratchDirPath(): String = File(ensureSession(), "scratch").path

    fun backupDirPath(): String = File(context.filesDir, "backups").path

    fun fail(e: McException) {
        if (e.message?.contains("already has items") == true) {
            offerOverwrite = true
        } else {
            errorDialog = friendlyError(e)
        }
        e.backupName?.let { doneBackupName = it }
    }

    fun failAny(e: Exception) {
        if (e is McException) fail(e)
        else errorDialog = "Something went wrong" to (e.message ?: "Unknown error")
    }

    fun doRestore(backupPath: String, displayName: String) {
        scope.launch {
            busy = "Restoring the backup…"
            try {
                val work = File(context.filesDir, "work/restore-${System.currentTimeMillis()}")
                val res = McBridge.restoreBackup(backupPath, work.path)
                doneOutputPath = res.outputPath
                doneIsRestore = true
                doneBackupName = displayName
                savedFlag = false
                applyResult = null
                step = Step.DONE
            } catch (e: Exception) {
                failAny(e)
            } finally {
                busy = null
            }
        }
    }

    fun payloadFor(pairs: List<Pair<String, String>>, allowVersion: Boolean, confirm: String? = null): String =
        McBridge.mappingsPayload(
            mappings = pairs,
            allowOverwrite = if (allowOverwrite) pairs.map { it.second } else autoOverwrite,
            allowVersionMismatch = allowVersion,
            confirmPlanId = confirm,
        )

    suspend fun buildPreviewNow() {
        val src = originalPath ?: return
        val tgt = serverPath ?: return
        val pairs = autoPairs
        if (pairs.isEmpty()) return
        try {
            var allowVersion = false
            plan = try {
                McBridge.buildPreview(src, tgt, payloadFor(pairs, false), scratchDirPath())
            } catch (e: McException) {
                // Older-record formats are still migrated record-by-record;
                // only the level.dat version stamp differs. Retry once
                // with the mismatch allowed instead of dead-ending the user.
                if (e.message?.contains("version", ignoreCase = true) == true) {
                    allowVersion = true
                    McBridge.buildPreview(src, tgt, payloadFor(pairs, true), scratchDirPath())
                } else {
                    throw e
                }
            }
            previewAllowVersion = allowVersion
            step = Step.PREVIEW
        } catch (e: Exception) {
            failAny(e)
        }
    }

    fun runPreview() {
        scope.launch {
            busy = "Working out who is who and building the preview…"
            try {
                buildPreviewNow()
            } finally {
                busy = null
            }
        }
    }

    fun runApply() {
        val p = plan ?: return
        val src = originalPath ?: return
        val tgt = serverPath ?: return
        val pairs = autoPairs
        scope.launch {
            busy = "Backing up the server world, then applying… big worlds can take a minute."
            try {
                val payload = payloadFor(pairs, previewAllowVersion, confirm = p.planId)
                val res = McBridge.applyMigration(
                    sourcePath = src,
                    serverZipPath = tgt,
                    workDir = File(ensureSession(), "out").path,
                    backupDir = backupDirPath(),
                    payloadJson = payload,
                    scratchDir = scratchDirPath(),
                )
                applyResult = res
                doneOutputPath = res.outputPath
                doneIsRestore = false
                doneBackupName = res.backupName
                savedFlag = false
                showApplyConfirm = false
                step = Step.DONE
            } catch (e: Exception) {
                showApplyConfirm = false
                failAny(e)
            } finally {
                busy = null
            }
        }
    }

    fun startOver() {
        val old = sessionDir
        step = Step.START
        originalPath = null
        originalName = null
        originalInfo = null
        serverPath = null
        serverName = null
        compare = null
        autoPairs = emptyList()
        autoOverwrite = emptyList()
        joinedDone = false
        allowOverwrite = false
        previewAllowVersion = false
        plan = null
        applyResult = null
        doneOutputPath = null
        doneIsRestore = false
        doneBackupName = null
        savedFlag = false
        sessionDir = null
        if (old != null) {
            scope.launch { withContext(Dispatchers.IO) { old.deleteRecursively() } }
        }
    }

    // Silent update check once per launch. Any failure (offline, GitHub
    // unreachable) simply means no popup — migrating worlds never needs
    // the network.
    LaunchedEffect(Unit) {
        val info = UpdateChecker.checkForUpdate(context)
        if (info != null) {
            val dismissed = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
                .getString("dismissed", null)
            if (dismissed != info.version) updateInfo = info
        }
    }

    val pickOriginal = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = "Reading your original world…"
            try {
                val name = withContext(Dispatchers.IO) { displayName(context, uri) }
                if (!name.endsWith(".mcworld", true) && !name.endsWith(".zip", true)) {
                    errorDialog = "That doesn't look like a .mcworld file" to
                        "You picked “$name”. Please choose the world file exported from " +
                        "Minecraft — it ends in .mcworld."
                } else {
                    val dest = File(ensureSession(), "original.mcworld")
                    withContext(Dispatchers.IO) { copyUriToFile(context, uri, dest) }
                    originalPath = dest.path
                    originalName = name
                    originalInfo = McBridge.inspect(dest.path, scratchDirPath())
                    step = Step.INSTRUCTIONS
                }
            } catch (e: Exception) {
                failAny(e)
            } finally {
                busy = null
            }
        }
    }

    val pickServer = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val src = originalPath ?: return@rememberLauncherForActivityResult
        scope.launch {
            busy = "Comparing the server world with your original…"
            try {
                val name = withContext(Dispatchers.IO) { displayName(context, uri) }
                if (!name.endsWith(".mcworld", true) && !name.endsWith(".zip", true)) {
                    errorDialog = "That doesn't look like a .mcworld file" to
                        "You picked “$name”. Please choose the world file downloaded " +
                        "from the server — it ends in .mcworld."
                } else {
                    val dest = File(ensureSession(), "server.mcworld")
                    withContext(Dispatchers.IO) { copyUriToFile(context, uri, dest) }
                    val cmp = McBridge.findNewPlayers(src, dest.path, scratchDirPath())
                    serverPath = dest.path
                    serverName = name
                    compare = cmp
                    // The engine has already matched everyone itself
                    // (exact account matches, pointer identity, then
                    // one-to-one elimination). No picking screen: the user
                    // can no longer swap two players' data by tapping the
                    // wrong row, and the engine still refuses duplicate or
                    // protected-record mappings as a backstop.
                    autoPairs = cmp.autoMappings
                    autoOverwrite = cmp.autoOverwrite
                    allowOverwrite = false
                    previewAllowVersion = false
                    plan = null
                    if (cmp.autoMappings.isNotEmpty()) {
                        busy = "Matching every player automatically…"
                        buildPreviewNow()
                    } else {
                        step = Step.PREVIEW
                    }
                }
            } catch (e: Exception) {
                failAny(e)
            } finally {
                busy = null
            }
        }
    }

    val pickBackup = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = "Reading the backup…"
            try {
                val name = withContext(Dispatchers.IO) { displayName(context, uri) }
                val work = File(context.filesDir, "work/restore-pick-${System.currentTimeMillis()}")
                val dest = File(work, "backup.zip")
                withContext(Dispatchers.IO) { copyUriToFile(context, uri, dest) }
                doRestore(dest.path, name)
            } catch (e: Exception) {
                failAny(e)
            } finally {
                busy = null
            }
        }
    }

    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data
        val out = doneOutputPath
        if (result.resultCode == Activity.RESULT_OK && uri != null && out != null) {
            scope.launch {
                busy = "Saving your world…"
                try {
                    withContext(Dispatchers.IO) {
                        val stream = context.contentResolver.openOutputStream(uri, "wt")
                            ?: throw IOException("Could not open the destination")
                        stream.use { os -> File(out).inputStream().use { it.copyTo(os) } }
                    }
                    savedFlag = true
                } catch (e: Exception) {
                    failAny(e)
                } finally {
                    busy = null
                }
            }
        }
    }

    fun launchSave() {
        val out = doneOutputPath ?: return
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, File(out).name)
        }
        saveLauncher.launch(intent)
    }

    LaunchedEffect(Unit) {
        try {
            McBridge.ping()
        } catch (e: Exception) {
            failAny(e)
        }
    }

    LaunchedEffect(step) {
        if (step == Step.START) {
            internalBackups = withContext(Dispatchers.IO) {
                File(context.filesDir, "backups").listFiles()
                    ?.filter { it.isFile && it.name.endsWith(".zip") }
                    ?.sortedByDescending { it.lastModified() }
                    ?: emptyList()
            }
        }
    }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.padding(16.dp)) {
                Text(
                    "Eternalz World Migrator",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "Move your phone world's players onto a Bedrock Dedicated " +
                        "Server — keeping inventories, XP and positions.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            busy?.let { msg ->
                Column(Modifier.padding(horizontal = 16.dp)) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(msg, style = MaterialTheme.typography.bodySmall)
                }
            }

            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (step) {
                    Step.START -> {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp)) {
                                Text(
                                    "Unofficial community tool",
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    "Unofficial. Works on copies — your picked files are never modified. Keep your own server backup.",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }

                        SectionTitle("1. Pick your original phone world")
                        Text(
                            "The world whose inventories, XP and positions you want to keep.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Button(
                            onClick = { pickOriginal.launch(arrayOf("*/*")) },
                            enabled = busy == null,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Pick original world (.mcworld)…") }

                        originalInfo?.let { info ->
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp)) {
                                    Text(originalName ?: "", fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "World version ${versionText(info.version)} • " +
                                            "${info.pointerCount} pointer record(s)",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    info.records.forEach { r ->
                                        Text(
                                            "• ${recordLabel(info.records, r.key)} — level ${r.level ?: "?"}, " +
                                                r.summary.countsText(),
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }
                            Button(
                                onClick = { step = Step.INSTRUCTIONS },
                                enabled = busy == null,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("Continue") }
                        }

                        SectionTitle("Restore a backup instead")
                        Text(
                            "If a migration went wrong, restore the exact server world " +
                                "from before it was applied, then upload that to your server.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        OutlinedButton(
                            onClick = { pickBackup.launch(arrayOf("*/*")) },
                            enabled = busy == null,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Pick a backup file…") }

                        if (internalBackups.isNotEmpty()) {
                            Text(
                                "Backups saved by this app:",
                                fontWeight = FontWeight.SemiBold,
                            )
                            internalBackups.take(5).forEach { f ->
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "${f.name} (${f.length() / 1024} KB)",
                                        Modifier.weight(1f),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    TextButton(
                                        onClick = { doRestore(f.path, f.name) },
                                        enabled = busy == null,
                                    ) { Text("Restore") }
                                }
                            }
                        }
                    }

                    Step.INSTRUCTIONS -> {
                        SectionTitle("2. Put the world on your server and join once")
                        val steps = listOf(
                            "Stop the server completely.",
                            "Replace its world folder with your .mcworld's contents. Keep online-mode=true.",
                            "Start it and join once with Minecraft.",
                            "Pick nothing up. Just join, then leave.",
                            "Stop the server fully. Wait for shutdown.",
                            "Download the world (.mcworld) from your host.",
                            "Pick that file below — we'll find your new player record.",
                        )
                        steps.forEachIndexed { i, s ->
                            Text("${i + 1}. $s", style = MaterialTheme.typography.bodyMedium)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = joinedDone, onCheckedChange = { joinedDone = it })
                            Text(
                                "I joined once, picked nothing up, left, and stopped the server",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        Button(
                            onClick = { pickServer.launch(arrayOf("*/*")) },
                            enabled = joinedDone && busy == null,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Pick the server world (.mcworld)…") }
                        if (serverName != null) {
                            Text(
                                "Server world picked: $serverName",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        TextButton(
                            onClick = { step = Step.START },
                            enabled = busy == null,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("← Back") }
                    }

                    Step.PREVIEW -> {
                        val p = plan
                        SectionTitle("3. Check, then tap Apply")
                        if (p == null) {
                            val cmp = compare
                            if (cmp != null && cmp.worldsEqual) {
                                Card(Modifier.fillMaxWidth()) {
                                    Column(
                                        Modifier.padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            "This file is still your original world",
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                        Text("Its player data is identical to your phone world — the server hasn't added anyone yet.")
                                        Text("1. Upload it to your host and start the server.")
                                        Text("2. Join once. Pick nothing up.")
                                        Text("3. Leave, then stop the server fully.")
                                        Text("4. Download the world and pick that file below.")
                                    }
                                }
                            } else {
                                Card(Modifier.fillMaxWidth()) {
                                    Column(
                                        Modifier.padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text("Nothing to fix yet", fontWeight = FontWeight.Bold)
                                        val doneNames = if (cmp != null) {
                                            cmp.alreadyDone.map { recordLabel(cmp.afterRecords, it) }
                                        } else {
                                            emptyList()
                                        }
                                        if (doneNames.isNotEmpty()) {
                                            Text("✓ Already correct on the server: ${doneNames.joinToString(", ")}")
                                        }
                                        if (cmp != null && cmp.unmatchedNew > 0) {
                                            Text(
                                                "The server created ${cmp.unmatchedNew} new player record(s), but the files contain no account link to tell who's who, so the app didn't guess. Nothing was changed."
                                            )
                                        } else {
                                            Text("No new player record was created on the server yet. If you still spawn with an empty inventory:")
                                            Text("1. Join the server once. Pick nothing up.")
                                            Text("2. Leave, then stop the server fully.")
                                            Text("3. Download the world again and pick that file below.")
                                        }
                                    }
                                }
                            }
                            Button(
                                onClick = { pickServer.launch(arrayOf("*/*")) },
                                enabled = busy == null,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("Pick the downloaded server world…") }
                            OutlinedButton(
                                onClick = { step = Step.INSTRUCTIONS },
                                enabled = busy == null,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("← Back to the steps") }
                        } else {
                            Text(
                                "Tap Apply only if this looks right. A backup is saved first, and nothing changes until you confirm.",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            p.pairs.forEachIndexed { idx, pair ->
                                Card(Modifier.fillMaxWidth()) {
                                    Column(
                                        Modifier.padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            pair.targetName ?: pair.sourceName ?: "Player ${idx + 1}",
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text("Gets their original items, XP and position back ✓")
                                        Text(
                                            "Level ${pair.result.level ?: "?"} • ${pair.result.countsText()}",
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                        Text("Position: ${pair.result.posText()}")
                                        Text(
                                            "On the server now: level ${pair.targetNow.level ?: "?"}, " +
                                                pair.targetNow.countsText(),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        pair.warnings.forEach { w ->
                                            Text(
                                                "Warning: $w",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.error,
                                            )
                                        }
                                    }
                                }
                            }
                            val cmp = compare
                            if (cmp != null && cmp.alreadyDone.isNotEmpty()) {
                                Card(Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(16.dp)) {
                                        Text("Already correct — left as they are ✓", fontWeight = FontWeight.SemiBold)
                                        cmp.alreadyDone.forEach { k ->
                                            Text("• ${recordLabel(cmp.afterRecords, k)}")
                                        }
                                    }
                                }
                            }
                            if (p.ownerChangedRecords > 0) {
                                Text(
                                    "Pets and leads will stay with their owners ✓",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                            InfoCard("Everyone else stays exactly as they are. No player records are created or deleted.")

                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = showDetails, onCheckedChange = { showDetails = it })
                                Text("Show the full technical plan")
                            }
                            if (showDetails) {
                                Text(
                                    p.details,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }

                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                OutlinedButton(
                                    onClick = { step = Step.INSTRUCTIONS },
                                    enabled = busy == null,
                                ) { Text("← Different file") }
                                Button(
                                    onClick = { showApplyConfirm = true },
                                    enabled = busy == null,
                                ) { Text("Apply ✓") }
                            }
                        }
                    }

                    Step.DONE -> {
                        if (doneIsRestore) {
                            SectionTitle("Backup restored")
                            Text(
                                "This is the exact world from the backup " +
                                    "${doneBackupName ?: ""} — the state before the migration " +
                                    "was applied.",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        } else {
                            SectionTitle("Migration applied")
                            Text(
                                "Your players' inventories, XP and positions were copied " +
                                    "onto their server records, and the result was verified " +
                                    "before writing. A backup was saved inside the app" +
                                    (doneBackupName?.let { " ($it)" } ?: "") + ".",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        Text(
                            "Upload it to your server (replace the whole world folder), keep online-mode=true, start and check in game.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Button(
                            onClick = { launchSave() },
                            enabled = busy == null && doneOutputPath != null,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                if (doneIsRestore) "Save the restored world (.mcworld)…"
                                else "Save the fixed world (.mcworld)…"
                            )
                        }
                        if (savedFlag) {
                            Text(
                                "Saved. You can now upload it to your server.",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        val backupPath = applyResult?.backupPath
                        if (!doneIsRestore && backupPath != null) {
                            OutlinedButton(
                                onClick = {
                                    doRestore(backupPath, applyResult?.backupName ?: "backup")
                                },
                                enabled = busy == null,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("Restore the backup instead…") }
                        }
                        OutlinedButton(
                            onClick = { startOver() },
                            enabled = busy == null,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Start over") }
                    }
                }
            }
        }
    }

    errorDialog?.let { (title, message) ->
        AlertDialog(
            onDismissRequest = { errorDialog = null },
            title = { Text(title) },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { errorDialog = null }) { Text("OK") }
            },
        )
    }

    if (offerOverwrite) {
        AlertDialog(
            onDismissRequest = { offerOverwrite = false },
            title = { Text("This player already has items on the server") },
            text = {
                Text(
                    "That usually means something was picked up after joining. " +
                        "Replace it with the phone version? The current server " +
                        "items for this player would be replaced."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    offerOverwrite = false
                    allowOverwrite = true
                    runPreview()
                }) { Text("Replace") }
            },
            dismissButton = {
                TextButton(onClick = { offerOverwrite = false }) { Text("Cancel") }
            },
        )
    }

    updateInfo?.let { info ->
        AlertDialog(
            onDismissRequest = {
                if (!updateBusy) {
                    context.getSharedPreferences("updates", Context.MODE_PRIVATE)
                        .edit().putString("dismissed", info.version).apply()
                    updateInfo = null
                    updateMessage = null
                }
            },
            title = { Text("Update available") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "Version ${info.version} is ready" +
                            (if (info.sizeBytes > 0) " (${info.sizeBytes / (1024 * 1024)} MB)" else "") +
                            ". It downloads and installs over this app — nothing is deleted."
                    )
                    if (updateBusy) Text("Downloading…")
                    updateMessage?.let { Text(it) }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !updateBusy,
                    onClick = {
                        scope.launch {
                            updateBusy = true
                            updateMessage = null
                            try {
                                val apk = UpdateChecker.download(context, info)
                                if (UpdateChecker.install(context, apk)) {
                                    updateInfo = null
                                } else {
                                    updateMessage =
                                        "Android needs your permission to install updates. " +
                                            "Tap Allow there, then tap Install update again."
                                }
                            } catch (e: Exception) {
                                updateMessage =
                                    "Download failed — check your connection and tap Install update again."
                            } finally {
                                updateBusy = false
                            }
                        }
                    },
                ) { Text(if (updateBusy) "Downloading…" else "Install update") }
            },
            dismissButton = {
                TextButton(
                    enabled = !updateBusy,
                    onClick = {
                        context.getSharedPreferences("updates", Context.MODE_PRIVATE)
                            .edit().putString("dismissed", info.version).apply()
                        updateInfo = null
                        updateMessage = null
                    },
                ) { Text("Later") }
            },
        )
    }

    if (showApplyConfirm) {
        val p = plan
        AlertDialog(
            onDismissRequest = { showApplyConfirm = false },
            title = { Text("Apply this migration?") },
            text = {
                Text(
                    "Plan ${p?.planId ?: ""} — ${p?.putsCount ?: "?"} record(s) will " +
                        "be written. We first save a verified backup of the server " +
                        "world inside the app, then write to a copy and check every " +
                        "record before packaging your fixed .mcworld. Your picked " +
                        "files are never modified."
                )
            },
            confirmButton = {
                TextButton(onClick = { runApply() }) { Text("Apply") }
            },
            dismissButton = {
                TextButton(onClick = { showApplyConfirm = false }) { Text("Not yet") }
            },
        )
    }
}
